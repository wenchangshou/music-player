#!/usr/bin/env python3
"""Cloud SQLite mirror of each device's local music library metadata.

Edge devices push a compact gzip-compressed metadata snapshot whenever their
persisted ``LocalLibrary.revision`` differs from what the relay holds. Web
clients can then browse/search/filter albums, artists, playlists and tracks
directly from the relay in milliseconds without waking or round-tripping to
the player.
"""
import base64
import hashlib
import hmac
import json
import os
import random
import re
import secrets
import sqlite3
import tempfile
import threading
import time
import unicodedata
from pathlib import Path

import album_labels
import classical_catalogue

MAX_TRACKS = 200_000
MAX_PLAYLISTS = 500
MAX_MIRROR_ARTWORK = 96 * 1024

# Matches LocalLibrary.ARTIST_SEPARATOR & CJK in Android.
_ARTIST_SEP = re.compile(r"\s*(?:~|;|；|、|\s/\s|\s+(?:feat\.?|ft\.|featuring)\s+)\s*", re.IGNORECASE)
_CJK = re.compile(r"[\u4e00-\u9fff\u3040-\u30ff\uac00-\ud7af]")
_CJK_COMMA = re.compile(r"\s*[,，]\s*")
_SPACES = re.compile(r"\s+")
_CLASSICAL_GENRE = re.compile(
    r"古典|歌剧|室内乐|协奏曲|交响|奏鸣曲|巴洛克|classical|baroque|opera|symphon|concerto|chamber|orchestral",
    re.IGNORECASE,
)
_CLASSICAL_CAT = re.compile(
    r"\b(Op\.?\s?\d|BWV\s?\d|KV?\.?\s?\d{2,3}|Hob\.|RV\s?\d|HWV\s?\d|WoO\s?\d)",
    re.IGNORECASE,
)
_CLASSICAL_CHOIR = re.compile(
    r"Choir|Chorus|Chor\b|Singverein|合唱团",
    re.IGNORECASE,
)
_CLASSICAL_ENSEMBLE = re.compile(
    r"Orchestr|Philharmoni|Symphon|Sinfoni|Quartet|Quartett|Ensemble|Choir|Consort|Staatskapelle|"
    r"交响乐团|爱乐|室内乐团|四重奏|合唱团|管弦乐团",
    re.IGNORECASE,
)
_CLASSICAL_COMPOSERS = [
    ("cpe_bach", "C.P.E. 巴赫 · C.P.E. Bach", ("carl philipp emanuel bach", "c.p.e. bach", "c. p. e. bach")),
    ("bach", "巴赫 · J. S. Bach", ("johann sebastian bach", "j. s. bach", "j.s. bach", "j.s.bach", "bach", "巴赫")),
    ("beethoven", "贝多芬 · L. v. Beethoven", ("beethoven", "贝多芬")),
    ("mozart", "莫扎特 · W. A. Mozart", ("mozart", "莫扎特")),
    ("chopin", "肖邦 · Frédéric Chopin", ("chopin", "肖邦")),
    ("mahler", "马勒 · Gustav Mahler", ("mahler", "马勒")),
    ("wagner", "瓦格纳 · Richard Wagner", ("wagner", "瓦格纳")),
    ("brahms", "勃拉姆斯 · Johannes Brahms", ("brahms", "勃拉姆斯")),
    ("tchaikovsky", "柴可夫斯基 · P. I. Tchaikovsky", ("tchaikovsky", "tschaikowsky", "柴可夫斯基", "柴科夫斯基")),
    ("schubert", "舒伯特 · Franz Schubert", ("schubert", "舒伯特")),
    ("schumann", "舒曼 · Robert Schumann", ("schumann", "舒曼")),
    ("haydn", "海顿 · Joseph Haydn", ("haydn", "海顿")),
    ("handel", "亨德尔 · G. F. Handel", ("handel", "händel", "亨德尔")),
    ("vivaldi", "维瓦尔第 · Antonio Vivaldi", ("vivaldi", "维瓦尔第")),
    ("debussy", "德彪西 · Claude Debussy", ("debussy", "德彪西")),
    ("ravel", "拉威尔 · Maurice Ravel", ("ravel", "拉威尔")),
    ("rachmaninoff", "拉赫玛尼诺夫 · S. Rachmaninoff", ("rachmaninoff", "rachmaninov", "拉赫玛尼诺夫")),
    ("prokofiev", "普罗科菲耶夫 · S. Prokofiev", ("prokofiev", "普罗科菲耶夫")),
    ("shostakovich", "肖斯塔科维奇 · D. Shostakovich", ("shostakovich", "肖斯塔科维奇")),
    ("stravinsky", "斯特拉文斯基 · Igor Stravinsky", ("stravinsky", "斯特拉文斯基")),
    ("dvorak", "德沃夏克 · Antonín Dvořák", ("dvorak", "dvořák", "德沃夏克")),
    ("sibelius", "西贝柳斯 · Jean Sibelius", ("sibelius", "西贝柳斯")),
    ("liszt", "李斯特 · Franz Liszt", ("liszt", "李斯特")),
    ("mendelssohn", "门德尔松 · Felix Mendelssohn", ("mendelssohn", "门德尔松")),
    ("bruckner", "布鲁克纳 · Anton Bruckner", ("bruckner", "布鲁克纳")),
    ("strauss", "理查·施特劳斯 · Richard Strauss", ("richard strauss", "r. strauss", "理查·施特劳斯", "施特劳斯")),
    ("verdi", "威尔第 · Giuseppe Verdi", ("verdi", "威尔第")),
    ("puccini", "普契尼 · Giacomo Puccini", ("puccini", "普契尼")),
    ("elgar", "埃尔加 · Edward Elgar", ("elgar", "埃尔加")),
    ("bartok", "巴托克 · Béla Bartók", ("bartok", "bartók", "巴托克")),
    ("paganini", "帕格尼尼 · Niccolò Paganini", ("paganini", "帕格尼尼")),
    ("saint-saens", "圣-桑 · Camille Saint-Saëns", ("saint-saens", "saint-saëns", "圣桑", "圣-桑")),
    ("grieg", "格里格 · Edvard Grieg", ("grieg", "格里格")),
    ("berlioz", "柏辽兹 · Hector Berlioz", ("berlioz", "柏辽兹")),
    ("satie", "萨蒂 · Erik Satie", ("erik satie", "萨蒂")),
    ("holst", "霍尔斯特 · Gustav Holst", ("gustav holst", "霍尔斯特")),
    ("vaughan-williams", "沃恩·威廉斯 · Vaughan Williams", ("vaughan williams", "沃恩·威廉斯")),
    ("mussorgsky", "穆索尔斯基 · M. Mussorgsky", ("mussorgsky", "穆索尔斯基")),
    ("rimsky-korsakov", "里姆斯基-科萨科夫 · Rimsky-Korsakov", ("rimsky-korsakov", "里姆斯基")),
    ("rossini", "罗西尼 · Gioachino Rossini", ("rossini", "罗西尼")),
    ("scarlatti", "斯卡拉蒂 · Domenico Scarlatti", ("scarlatti", "斯卡拉蒂")),
    ("telemann", "泰勒曼 · Georg Philipp Telemann", ("telemann", "泰勒曼")),
    ("purcell", "珀塞尔 · Henry Purcell", ("purcell", "珀塞尔")),
    ("faure", "福雷 · Gabriel Fauré", ("fauré", "gabriel faure", "福雷")),
    ("bizet", "比才 · Georges Bizet", ("bizet", "比才")),
    ("smetana", "斯美塔那 · Bedřich Smetana", ("smetana", "斯美塔那")),
    ("scriabin", "斯克里亚宾 · Alexander Scriabin", ("scriabin", "斯克里亚宾")),
    ("poulenc", "普朗克 · Francis Poulenc", ("poulenc", "普朗克")),
    ("messiaen", "梅西安 · Olivier Messiaen", ("messiaen", "梅西安")),
    ("glass", "菲利普·格拉斯 · Philip Glass", ("philip glass", "菲利普·格拉斯")),
    ("part", "阿沃·帕特 · Arvo Pärt", ("arvo pärt", "arvo part", "阿沃·帕特")),
    ("respighi", "雷斯皮基 · Ottorino Respighi", ("respighi", "雷斯皮基")),
    ("delibes", "德利布 · Léo Delibes", ("delibes", "德利布")),
    ("adam", "亚当 · Adolphe Adam", ("adolphe adam", "亚当")),
    ("gorecki", "古雷茨基 · Henryk Górecki", ("gorecki", "górecki", "古雷茨基")),
    ("einaudi", "埃伊纳乌迪 · Ludovico Einaudi", ("einaudi", "埃伊纳乌迪")),
    ("max-richter", "马克斯·里希特 · Max Richter", ("max richter", "马克斯·里希特")),
    ("chen-gang", "陈钢 · Chen Gang", ("chen gang", "陈钢")),
    ("he-zhanhao", "何占豪 · He Zhanhao", ("he zhanhao", "he zhang hao", "何占豪")),
]
_WORK_COLON = re.compile(r"^(.+?)\s*[:：]\s*(.+)$")
_WORK_ROMAN = re.compile(r"^(.+?)\s*[-–—]\s*((?:[IVX]+\.|No\.\s*\d+|Mov\.|Allegro|Adagio|Andante|Presto|Largo|Lento|Scherzo|Finale|Moderato|Vivace|Menuetto|Minuet|Rondo|Grave|Maestoso).*)$", re.IGNORECASE)
_CONDUCTOR_HINT = re.compile(
    r"Karajan|Abbado|Bernstein|Solti|Böhm|Bohm|Furtwängler|Toscanini|Klemperer|Haitink|Rattle|Barenboim|"
    r"Dudamel|Muti|Boulez|Chailly|Jansons|Nelsons|Thielemann|Gergiev|Ozawa|Mehta|Maazel|Szell|Reiner|"
    r"Walter|Beecham|Barbirolli|Gardiner|Harnoncourt|Pinnock|Hogwood|Savall|Herreweghe|Suzuki|Koopman|"
    r"卡拉扬|阿巴多|伯恩斯坦|索尔蒂|富特文格勒|克伦佩勒|拉特尔|巴伦博伊姆|小泽征尔",
    re.IGNORECASE,
)
# Chinese names for performers who actually appear in this library. The credit
# key stays the original spelling; only the label shown in the shelf changes.
_PERFORMER_LABELS = (
    (("herbert von karajan", "von karajan"), "卡拉扬"),
    (("andris nelsons",), "尼尔森斯"),
    (("berliner philharmoniker", "berlin philharmonic"), "柏林爱乐乐团"),
    (("wiener philharmonic orchestra", "wiener philharmoniker", "vienna philharmonic"), "维也纳爱乐乐团"),
    (("wiener singverein",), "维也纳歌唱协会"),
    (("boston symphony orchestra",), "波士顿交响乐团"),
    (("san francisco symphony",), "旧金山交响乐团"),
    (("czech philharmonic",), "捷克爱乐乐团"),
    (("london philharmonic orchestra",), "伦敦爱乐乐团"),
    (("budapest festival orchestra",), "布达佩斯节日乐团"),
    (("cincinnati symphony orchestra",), "辛辛那提交响乐团"),
    (("st. louis symphony orchestra", "saint louis symphony orchestra"), "圣路易斯交响乐团"),
    (("new world symphony",), "新世界交响乐团"),
    (("orchestra of the royal opera house, covent garden",), "科文特花园皇家歌剧院管弦乐团"),
    (("academy of st martin in the fields chorus", "academy of st. martin in the fields chorus"), "圣马丁室内乐团合唱团"),
    (("academy of st martin in the fields", "academy of st. martin in the fields"), "圣马丁室内乐团"),
    (("tonkunstler-orchester", "tonkünstler-orchester"), "下奥地利音协乐团"),
    (("phoenix chorale",), "凤凰合唱团"),
    (("john alldis choir",), "奥尔迪斯合唱团"),
    (("kronos quartet",), "克罗诺斯四重奏"),
    (("attacca quartet",), "阿塔卡四重奏"),
    (("bay brass",), "海湾铜管乐团"),
    (("alarm will sound",), "警报将响"),
    (("gundula janowitz",), "雅诺维茨"),
    (("hilde rossel-majdan", "hilde rössel-majdan"), "勒塞尔-迈丹"),
    (("waldemar kmentt",), "克门特"),
    (("walter berry",), "瓦尔特·贝里"),
    (("glenn gould",), "古尔德"),
    (("andras schiff", "andrás schiff"), "希夫"),
    (("maurizio pollini",), "波利尼"),
    (("yo-yo ma", "yoyo ma"), "马友友"),
    (("alfred brendel",), "布伦德尔"),
    (("chloe chua",), "蔡珂宜"),
    (("pablo casals",), "卡萨尔斯"),
    (("janos starker", "jános starker"), "施塔克"),
    (("anastasia kobekina",), "科别金娜"),
    (("yunchan lim", "lim yunchan"), "林允灿"),
    (("zhu xiao-mei", "zhu xiaomei"), "朱晓玫"),
    (("raphael pichon", "raphaël pichon"), "皮雄"),
    (("lazar berman",), "贝尔曼"),
    (("ivo pogorelich", "ivo pogorelić"), "波格雷里奇"),
    (("tom hicks",), "汤姆·希克斯"),
    (("meng-chieh liu", "liu meng-chieh"), "刘孟捷"),
    (("arthur rubinstein",), "鲁宾斯坦"),
    (("nikolaus harnoncourt",), "哈农库特"),
    (("alice sara ott",), "爱丽丝·纱良·奥特"),
    (("anna lapwood",), "拉普伍德"),
    (("arthur grumiaux",), "格吕米欧"),
    (("emil gilels",), "吉列尔斯"),
    (("joshua bell",), "约书亚·贝尔"),
    (("maxim emelyanychev",), "叶梅利亚尼切夫"),
    (("yuja wang",), "王羽佳"),
    (("geza anda", "géza anda"), "安达"),
    (("martha argerich",), "阿格里奇"),
    (("charles dutoit",), "迪图瓦"),
    (("lahav shani",), "沙尼"),
    (("seong-jin cho", "cho seong-jin"), "赵成珍"),
    (("allison charney",), "查尼"),
    (("dame joan sutherland", "joan sutherland"), "萨瑟兰"),
    (("helene grimaud", "hélène grimaud"), "格里莫"),
    (("clarice jensen",), "克拉丽斯·詹森"),
    (("friedrich gulda",), "古尔达"),
    (("krystian zimerman",), "齐默尔曼"),
    (("teodor currentzis",), "库伦齐斯"),
    (("luciano pavarotti",), "帕瓦罗蒂"),
    (("tom krause",), "克劳泽"),
    (("christian ferras",), "费拉斯"),
    (("john wilson",), "约翰·威尔逊"),
    (("montserrat caballe", "montserrat caballé"), "卡瓦列"),
    (("nicolai ghiaurov", "nicolaï ghiaurov", "nicolai ghiaurov"), "吉奥罗夫"),
    (("sabin markov",), "马尔科夫"),
    (("sasha cooke",), "萨莎·库克"),
    (("anna tomowa-sintow",), "托莫娃-辛托"),
    (("ian bousfield",), "鲍斯菲尔德"),
    (("ileana cotrubas",), "科特鲁巴什"),
    (("jess gillam",), "吉勒姆"),
    (("measha brueggergosman-lee", "measha brueggergosman"), "布吕格戈斯曼"),
    (("michel schwalbe", "michel schwalbé"), "施瓦尔贝"),
    (("peter pears",), "皮尔斯"),
    (("felix ayo",), "阿约"),
    (("janine jansen",), "扬森"),
    (("arturo benedetti michelangeli",), "米凯兰杰利"),
    (("ludovico einaudi",), "埃伊纳乌迪"),
    (("henryk gorecki", "henryk górecki"), "古雷茨基"),
    (("max richter",), "里希特"),
    (("hector berlioz",), "柏辽兹"),
    (("bayerisches staatsorchester",), "巴伐利亚国家乐团"),
    (("bruno walter",), "布鲁诺·瓦尔特"),
    (("catarina ligendza",), "利根扎"),
    (("catherine gayer",), "盖尔"),
    (("hans graf",), "汉斯·格拉夫"),
    (("singapore symphony orchestra",), "新加坡交响乐团"),
    (("ziyu he",), "何子毓"),
    (("jin ta", "ta jin"), "金塔"),
    (("rodolfo barraez", "rodolfo barráez"), "巴拉埃斯"),
    (("ng pei-sian", "ng pei sian", "pei-sian ng"), "吴沛轩"),
    (("mario venzago",), "文扎戈"),
    (("christa ludwig",), "克丽斯塔·路德维希"),
    (("clara haskil",), "哈斯基尔"),
    (("columbia symphony orchestra",), "哥伦比亚交响乐团"),
    (("david oistrakh", "david oïstrakh"), "奥伊斯特拉赫"),
    (("dawn upshaw",), "厄普肖"),
    (("dietrich fischer-dieskau",), "菲舍尔-迪斯考"),
    (("donald grobe",), "格罗贝"),
    (("edda moser",), "埃达·莫泽"),
    (("emerson string quartet",), "爱默生弦乐四重奏"),
    (("ernest ansermet",), "安塞美"),
    (("orchestre de la suisse romande",), "瑞士罗曼德乐团"),
    (("erwin wohlfahrt",), "沃尔法特"),
    (("gala orchestra",), "加拉乐团"),
    (("george szell",), "塞尔"),
    (("gerhard stolze",), "施托尔策"),
    (("hagen quartett", "hagen quartet"), "哈根四重奏"),
    (("helen donath",), "海伦·多纳特"),
    (("helga dernesch",), "德内施"),
    (("helge brilioth",), "布里利奥特"),
    (("hilary cronin",), "希拉里·克罗宁"),
    (("itzhak perlman",), "帕尔曼"),
    (("jascha heifetz",), "海菲兹"),
    (("jess thomas",), "杰斯·托马斯"),
    (("joe hisaishi",), "久石让"),
    (("jon vickers",), "乔恩·维克斯"),
    (("josephine veasey",), "约瑟芬·维齐"),
    (("karl ridderbusch",), "里德布什"),
    (("kathryn stott",), "凯瑟琳·斯托特"),
    (("le choeur des femmes de l'orchestre symphonique de montreal", "le choeur des femmes de l’orchestre symphonique de montréal"), "蒙特利尔交响乐团女声合唱团"),
    (("orchestre symphonique de montreal", "orchestre symphonique de montréal"), "蒙特利尔交响乐团"),
    (("leon spierer",), "施皮雷尔"),
    (("leonard bernstein",), "伯恩斯坦"),
    (("liselotte rebmann",), "雷布曼"),
    (("london sinfonietta soloists", "london sinfonietta"), "伦敦小交响乐团"),
    (("louisa fuller",), "路易莎·富勒"),
    (("mario del monaco",), "德尔·莫纳科"),
    (("martti talvela",), "塔尔韦拉"),
    (("mstislav rostropovich",), "罗斯特罗波维奇"),
    (("new york philharmonic", "new york philharmonic orchestra"), "纽约爱乐乐团"),
    (("oralia dominguez",), "多明格斯"),
    (("orchestre philharmonique de monte-carlo", "orchestre philharmonique de monte‐carlo"), "蒙特卡洛爱乐乐团"),
    (("renata tebaldi",), "泰巴尔迪"),
    (("robert kerns",), "罗伯特·克恩斯"),
    (("royal concertgebouw orchestra",), "皇家音乐厅管弦乐团"),
    (("regine crespin", "régine crespin"), "克雷斯潘"),
    (("simone mangelsdorff",), "曼格尔斯多夫"),
    (("thomas stewart",), "托马斯·斯图尔特"),
    (("vladimir horowitz",), "霍洛维茨"),
    (("wilhelm kempff",), "肯普夫"),
    (("yundi li", "li yundi"), "李云迪"),
    (("zoltan kelemen", "zoltán kelemen"), "凯莱门"),
    (("alberto erede",), "埃雷德"),
    (("eugen jochum",), "约胡姆"),
    (("fausto cleva",), "克莱瓦"),
    (("francesco molinari-pradelli",), "莫利纳里-普拉代利"),
    (("franco capuana",), "卡普安纳"),
    (("gianandrea gavazzeni",), "加瓦泽尼"),
    (("lamberto gardelli",), "加尔代利"),
    (("oliviero de fabritiis",), "德·法布里蒂斯"),
    (("richard bonynge",), "博宁吉"),
    (("sir georg solti", "georg solti"), "索尔蒂"),
    (("sir malcolm sargent", "malcolm sargent"), "萨金特"),
    (("tullio serafin",), "塞拉芬"),
    (("coro dell'accademia nazionale di santa cecilia",), "圣切奇利亚学院合唱团"),
    (("orchestra dell'accademia nazionale di santa cecilia",), "圣切奇利亚学院乐团"),
    (("new philharmonia orchestra",), "新爱乐乐团"),
    (("orchestra del maggio musicale fiorentino",), "佛罗伦萨五月音乐节乐团"),
    (("orchestra of the royal opera house",), "皇家歌剧院管弦乐团"),
    (("the cleveland orchestra", "cleveland orchestra"), "克利夫兰乐团"),
    (("wiener philharmoniker",), "维也纳爱乐乐团"),
)


def _performer_fold(text):
    text = re.sub(r"[\u2010\u2011\u2012\u2013\u2014\u2212]", "-", text or "")
    text = text.replace("'", "").replace("’", "").replace("ʼ", "")
    return _ascii_fold(text)


def _lookup_performer(text):
    folded = _performer_fold(text)
    if not folded:
        return None
    return _performer_index().get(folded)


def _performer_index():
    global _PERFORMER_BY_FOLD
    if _PERFORMER_BY_FOLD is None:
        table = {}
        for aliases, label in _PERFORMER_LABELS:
            for alias in aliases:
                table.setdefault(_performer_fold(alias), label)
        _PERFORMER_BY_FOLD = table
    return _PERFORMER_BY_FOLD


_PERFORMER_BY_FOLD = None


def display_performer(name):
    """Chinese name with the original credit kept after it."""
    text = (name or "").strip()
    if not text or _CJK.search(text):
        return text
    found = _lookup_performer(text)
    if found:
        return text if found == text else f"{found} · {text}"
    if "," in text:
        parts = [part.strip() for part in re.split(r"\s*,\s*", text) if part.strip()]
        shown = [display_performer(part) for part in parts]
        if shown != parts:
            return "、".join(shown)
    return text


def _match_classical_composer(text):
    if not text:
        return None
    low = text.lower()
    for key, label, aliases in _CLASSICAL_COMPOSERS:
        for alias in aliases:
            if alias in low:
                return (key, label)
    return None


def _is_classical_mirror(track):
    flag = track.get("classical")
    if flag is True or flag == 1:
        return True
    if flag is False or flag == 0:
        return False
    genre = track.get("genre") or ""
    if genre and _CLASSICAL_GENRE.search(genre):
        return True
    hay = f"{track.get('title', '')} {track.get('album', '')}"
    people = f"{track.get('artist', '')} {track.get('albumArtist', '')}"
    if _CLASSICAL_CAT.search(hay):
        return True
    if _match_classical_composer(f"{people} {hay}") and not re.search(r"pop|rock|hip-hop|jazz|folk", genre, re.IGNORECASE):
        return True
    if _CLASSICAL_ENSEMBLE.search(people) and not re.search(r"pop|rock|hip-hop|jazz", genre, re.IGNORECASE):
        return True
    return False


_ROMAN_INDEX = {
    name: index + 1
    for index, name in enumerate([
        "i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x",
        "xi", "xii", "xiii", "xiv", "xv", "xvi", "xvii", "xviii", "xix", "xx",
    ])
}
_CN_INDEX = {char: index + 1 for index, char in enumerate("一二三四五六七八九十")}
# Groups: 1 roman, 2 第N乐章, 3 No./Mov., 4 bare arabic, 5 body.
_MOVEMENT_HEAD = re.compile(
    r"^(?:([IVXLCDM]{1,6})\s*[.、]\s*"
    r"|第\s*([一二三四五六七八九十]{1,3}|\d{1,2})\s*乐章\s*"
    r"|(?:No\.?|Mov(?:ement)?\.?)\s*(\d{1,2})\s*[.、:：\-–—]?\s*"
    r"|(\d{1,2})\s*[.、]\s*)(.*)$",
    re.IGNORECASE,
)
_TEMPO_START = re.compile(
    r"^(?:allegro|adagio|andante|andantino|largo|larghetto|presto|prestissimo|moderato|vivace|"
    r"grave|lento|menuetto|minuet|scherzo|rondo|finale|overture|prelude|prélude|"
    r"allemande|courante|corrente|sarabande|gigue|giga|gavotte|gavottes|aria|fugue|fuga|"
    r"chaconne|passacaglia|pastorale|capriccio|maestoso|adagietto|"
    r"menuet|menuets|minuets|bourree|bourrée|bourée|bouree|praeludium)\b",
    re.IGNORECASE,
)
_WORK_FORM = re.compile(
    r"\b(symphony|concerto|sonata|quartet|quintet|suite|partita|mass|requiem|opera|oratorio|"
    r"cantata|op\.?\s*\d|bwv|hwv|\brv\b|k\.?\s*\d+)\b|交响|协奏|奏鸣|组曲|弥撒|安魂|歌剧",
    re.IGNORECASE,
)
_GENERIC_DISC = re.compile(r"(?i)^(cd|disc|disk)\s*\d+$|^第?\s*\d+\s*碟$")
_CATALOGUE_CODE = re.compile(
    r"(?i)\b(Op(?:us|\.)?\s*\d+[a-z]?(?:\s*,?\s*No\.?\s*\d+)?|"
    r"BWV\s*\d+[a-z]?|KV?\.?\s*\d+[a-z]?|RV\s*\d+[a-z]?|HWV\s*\d+[a-z]?|WWV\s*\d+[a-z]?|"
    r"WoO\s*\d+[a-z]?|H\.\s*\d+|S\.\s*\d{2,4}|D\.\s*\d{2,4}|[LM]\.\s*\d+|JB\s*\d+|TrV\s*\d+)\b"
)
_NO_BEFORE = re.compile(r"(?i)\bno\.?\s*(\d+)\b")
_LARGE_FORM = re.compile(r"symphon|concerto|交响|协奏", re.IGNORECASE)
_ACT = re.compile(r"(?i)(?:,|\s|/)\s*(?:act|tableau)\s+(?:[ivx]+|\d+)\b")
_PIECE_SIDE = re.compile(
    r"(?i)^(?:no\.?\s*\d+|nocturne|etude|étude|waltz|mazurka|impromptu|polonaise|ballade|prelude|prélude)\b"
)
_MASS_SECTION = re.compile(
    r"(?i)\b(kyrie|gloria|credo|sanctus|benedictus|agnus|osanna|introitus|dona nobis)\b"
)
_VARIATION_LABEL = re.compile(r"(?i)^(aria\b|variation\b|variatio\b)")
_VERSION_MARK = re.compile(
    r"\((?:(?:19|20)\d{2}\s+(?:version|recording)|recorded\s+(?:19|20)\d{2})\)",
    re.IGNORECASE,
)
_DASHED_ROMAN = re.compile(r"-{2,}\s*([lLiIvVxX]{1,6})\s*[.、]\s*")
_ROMAN_SUFFIX = re.compile(r"^(?P<stem>.+?)\s+(?P<roman>I{1,3}|IV|VI{0,3}|IX|XI{0,3}|X)$")
_NUMBERED_SECTION = re.compile(r"(?i)^(spring|summer|autumn|winter|fall)\s+\d+$")
_COLLECTION_ALBUM = re.compile(
    r"[;&]|\s+(?:&|and|und|et)\s+|"
    r"\b(?:symphonies|concertos|sonatas|quartets|preludes|nocturnes|etudes|études|retrospective|gala|recital)\b",
    re.IGNORECASE,
)
_MASS_ALBUM = re.compile(r"(?i)mass|missa|requiem|弥撒|安魂")
# "BWV 846-893" names a span of works. The first number is not itself the work.
_CATALOGUE_SPAN = re.compile(
    r"(?i)\b(?:op|bwv|kv?|rv|hwv|woo|h|s|d)\.?\s*\d+[a-z]?\s*[-–—]\s*\d+"
)
_VARIATION_WORD = re.compile(r"variation|variatio", re.IGNORECASE)


def _strip_leading_composer(title):
    text = (title or "").strip()
    match = re.match(r"^(.{2,36}?)\s*[:：]\s+(.+)$", text)
    if match and _match_classical_composer(match.group(1)) and _movement_head(match.group(1)) is None:
        return match.group(2).strip()
    return text


def _normalize_dashed_roman(title):
    """"Op. 64--l." is "Op. 64: I." when a lower-case L was substituted for I."""
    def roman(match):
        token = match.group(1).lower().replace("l", "i")
        return f": {token.upper()}. "
    return _DASHED_ROMAN.sub(roman, title or "")


def _strip_leading_credit(title, names):
    """A leading "Surname:" is the credit, not the work. "Gloria :" is a section and stays."""
    text = _strip_leading_composer(title)
    if text != (title or "").strip():
        return _strip_leading_credit(text, names)
    match = re.match(r"^(.{2,32}?)\s*[:：]\s+(.+)$", text)
    if not match:
        return text
    left, right = match.group(1).strip(), match.group(2).strip()
    if _CATALOGUE_CODE.search(left) or _WORK_FORM.search(left) or _movement_head(left) is not None:
        return text
    words = re.findall(r"[a-z]{3,}", _ascii_fold(left))
    credits = _ascii_fold(names or "")
    if words and len(words) <= 3 and all(re.search(rf"\b{re.escape(word)}\b", credits) for word in words):
        return right
    return text


def _album_names_one_work(album):
    """True when the album title names one symphony, mass or catalogued work, not a collection."""
    cleaned = _clean_album_title(album)
    if not cleaned or _CATALOGUE_SPAN.search(cleaned) or _COLLECTION_ALBUM.search(cleaned):
        return False
    if "," in cleaned and _match_classical_composer(cleaned.split(",", 1)[1]):
        return False
    codes = list(_CATALOGUE_CODE.finditer(cleaned))
    if len(codes) > 1:
        return False
    if len(codes) == 1:
        return True
    forms = re.findall(
        r"\b(symphony|symphonie|concerto|sonata|quartet|quintet|mass|missa|requiem)\b",
        cleaned,
        re.IGNORECASE,
    )
    return len(forms) == 1


def _without_act(work):
    cleaned = _ACT.sub("", work or "").strip(" ,:-–—")
    return cleaned or work


def _shares_album_words(work, album):
    work_words = {word.lower() for word in re.findall(r"[A-Za-z]{5,}", work or "")}
    album_words = {word.lower() for word in re.findall(r"[A-Za-z]{5,}", album or "")}
    if work_words & album_words:
        return True
    stems = {word[:-1] for word in album_words if word.endswith("s")}
    return bool(work_words & stems)


def _belongs_with_album_work(work, album):
    """A section, variation or mass movement joins the one work named by the album."""
    if _shares_album_words(work, album):
        return True
    if _VARIATION_LABEL.search(work or ""):
        return True
    return bool(_MASS_ALBUM.search(album or "") and _MASS_SECTION.search(work or ""))


def _catalogue_in(text):
    """A catalogue range is a collection, so it must not identify one work."""
    return _CATALOGUE_CODE.search(_CATALOGUE_SPAN.sub(" ", text or ""))


def _adopt_album_catalogue(work, movement, album):
    """A section title such as 'Requiem (Introitus)' joins the single work named by the album."""
    if _catalogue_in(work):
        return _without_act(work), movement
    if _CATALOGUE_SPAN.search(album or ""):
        return _without_act(work), movement
    codes = list(_CATALOGUE_CODE.finditer(album or ""))
    if len(codes) != 1 or not _belongs_with_album_work(work, album):
        return _without_act(work), movement
    cleaned = _clean_album_title(album)
    if not _CATALOGUE_CODE.search(cleaned):
        cleaned = f"{work}, {codes[0].group(1)}"
    section = movement if movement and movement != cleaned else work
    return _without_act(cleaned), section


def _parse_work_movement(title, album, work_tag="", part_tag="", names=""):
    tagged = (work_tag or "").strip()
    if tagged and _movement_head(tagged) is None:
        movement = (part_tag or "").strip()
        if not movement:
            stripped = title or ""
            if stripped.lower().startswith(tagged.lower()) and len(stripped) > len(tagged):
                movement = re.sub(r"^[\s:：\-–—/]+", "", stripped[len(tagged):]).strip()
            elif stripped and stripped.lower() != tagged.lower():
                movement = stripped
        work, movement = _adopt_album_catalogue(tagged, movement or (title or ""), album)
        return work, movement
    raw = _normalize_dashed_roman((title or "").strip())
    t = _strip_leading_credit(raw, names)
    # "II. Adagio - Presto" is one movement. The dash is inside the tempo, not a work separator.
    if _movement_head(t):
        return t, t
    m = _WORK_COLON.match(t)
    if m and len(m.group(1).strip()) >= 3:
        left, right = m.group(1).strip(), m.group(2).strip()
        # "Nocturnes, Op. 27: No. 1" is one piece. "Book 1: Prelude … BWV 846" is that prelude.
        if _PIECE_SIDE.match(right) and not _CATALOGUE_CODE.search(right):
            head = _movement_head(right)
            piece = head is None or bool(head[1] and re.match(r"(?i)^in\b", head[1]))
            if piece:
                return _adopt_album_catalogue(t, t, album)
        if _CATALOGUE_CODE.search(right) and not _CATALOGUE_CODE.search(left):
            return _parse_work_movement(right, album, "", "", names)
        # "Gloria : Quoniam…" is a section of the mass named by the album.
        return _adopt_album_catalogue(left, right, album)
    m = _WORK_ROMAN.match(t)
    if m and len(m.group(1).strip()) >= 3:
        return m.group(1).strip(), m.group(2).strip()
    work = t or album or "未知作品"
    movement = t
    return _adopt_album_catalogue(work, movement, album)


def _movement_head(title):
    """Return (index, body) when the whole title is a movement label. Index 0 is an unnumbered tempo."""
    text = (title or "").strip()
    if not text or len(text) > 96 or _CATALOGUE_CODE.search(text):
        return None
    match = _MOVEMENT_HEAD.match(text)
    if match:
        body = (match.group(5) or "").strip()
        if _WORK_FORM.search(body):
            return None
        if match.group(1):
            index = _ROMAN_INDEX.get(match.group(1).lower())
            return (index, body) if index else None
        if match.group(2):
            token = match.group(2)
            index = int(token) if token.isdigit() else _CN_INDEX.get(token, 0)
            return (index, body) if index else None
        if match.group(3):
            # "No. 1 in C-Sharp Minor" and "No. 1, Bygone Beguine" are pieces.
            # "No. 1 Allegro" is a movement.
            if re.match(r"(?i)in\b", body) or not _TEMPO_START.match(body):
                return None
            return int(match.group(3)), body
        if match.group(4) and _TEMPO_START.match(body):
            return int(match.group(4)), body
        return None
    if _TEMPO_START.match(text) and not _WORK_FORM.search(text):
        return 0, text
    return None


def _movement_body(title):
    head = _movement_head(title)
    if head and head[1]:
        return name_key(head[1])
    return name_key(title)


def _ascii_fold(text):
    folded = unicodedata.normalize("NFKD", text or "")
    return "".join(ch for ch in folded if not unicodedata.combining(ch)).lower()


def _composer_folded():
    """Fold each composer alias once. Identity resolution looks these up for every track."""
    global _COMPOSER_FOLDED
    if _COMPOSER_FOLDED is None:
        _COMPOSER_FOLDED = [
            (key, label, tuple(_ascii_fold(alias) for alias in aliases))
            for key, label, aliases in _CLASSICAL_COMPOSERS
        ]
    return _COMPOSER_FOLDED


_COMPOSER_FOLDED = None


_INTERIOR_DANCE = re.compile(
    r"\b(allemande|courante|corrente|sarabande|gigue|giga|menuet|minuet|bourr?ee|gavotte)\b"
)
_OPENING_MOVEMENT = re.compile(
    r"^(prelude|preludio|praeludium|ouverture|overture|intrada|sinfonia|toccata)\b"
)


def _opens_new_cycle(body, current):
    """A new dance cycle starts when an opening movement returns after later dances.

    Numbered movements already split when the index restarts. Unnumbered suites
    (Prelude, Allemande, Courante, …, Prelude) need the same boundary. A run of
    bare preludes, or "Prelude and Fugue", does not split.
    """
    if not current:
        return False
    folded = _ascii_fold(body)
    if any(word in folded for word in ("fugue", "fuga", "赋格")):
        return False
    if not _OPENING_MOVEMENT.match(folded):
        return False
    return any(_INTERIOR_DANCE.search(_ascii_fold(item["head"][1] or "")) for item in current)


def _album_composer_credit(album):
    """'Brahms : The Four Symphonies' names Brahms. A name merely inside the title does not."""
    match = re.match(r"^(.{2,40}?)\s*[:：]\s+\S", (album or "").strip())
    if not match:
        return None
    named = _composers_named(match.group(1))
    if len(named) == 1:
        return named[0]
    return None


def _clean_album_title(album):
    text = (album or "").strip()
    match = re.match(r"^(.{2,40}?)\s*[:：]\s+(.+)$", text)
    if match and _match_classical_composer(match.group(1)):
        text = match.group(2).strip()
    folded = _ascii_fold(text)
    for _key, _label, tokens in _composer_folded():
        if folded in tokens:
            return ""
    return text


def _season_name(titles):
    if len(titles) < 3:
        return None
    first, second, third = (_movement_body(titles[0]), _movement_body(titles[1]), _movement_body(titles[2]))
    if first == "allegro" and second.startswith("largo") and "pastorale" in third:
        return "春 · La Primavera, RV 269"
    if "non molto" in first and second.startswith("adagio") and "presto" in third:
        return "夏 · L'estate, RV 315"
    if first == "allegro" and "adagio molto" in second and third == "allegro":
        return "秋 · L'autunno, RV 293"
    if "non molto" in first and second.startswith("largo") and third == "allegro":
        return "冬 · L'inverno, RV 297"
    return None


def _capriccio_name(titles):
    if any("capriccio" in _movement_body(title) for title in titles):
        return "随想协奏曲"
    return None


def _work_key(composer_key, title, album="", ordinal=0, disambiguate=False):
    comp = composer_key or "unknown"
    probe = "work" if comp == "unknown" else comp
    clean = (title or "").strip()
    match = _catalogue_in(clean)
    if match and probe != "unknown":
        code = re.sub(r"[\s.]", "", match.group(1).lower()).replace(",", "#")
        if code.startswith("kv") and len(code) > 2 and code[2].isdigit():
            code = "k" + code[2:]
        if code.startswith("opus") and len(code) > 4 and code[4].isdigit():
            code = "op" + code[4:]
        sub = ""
        if "no" not in code and not _LARGE_FORM.search(clean):
            number = _NO_BEFORE.search(clean[:match.start()]) or _NO_BEFORE.search(clean[match.end():])
            if number:
                sub = "#no" + number.group(1)
        key = f"{probe}::cat:{code}{sub}"
    else:
        norm = name_key(re.sub(r"\([^)]*\)", " ", clean))
        norm = _SPACES.sub(" ", re.sub(r"[^a-z0-9\u4e00-\u9fff]+", " ", norm)).strip()
        if not norm:
            norm = hashlib.sha1(clean.encode("utf-8")).hexdigest()[:10]
        key = f"{probe}::title:{norm}"
    if disambiguate:
        key = f"{key}\0{name_key(album)}#{ordinal}"
    if comp == "unknown":
        sep = key.find("::")
        key = "unknown" + key[sep:]
    return key


def _album_title_is_also_a_piece(prepared, sample):
    """The recital 'Firedove' also contains a piece called Firedove. The prelude pair is not that piece."""
    album = name_key(_clean_album_title(sample.get("album")))
    if not album:
        return False
    for item in prepared:
        track = item["track"]
        if name_key(track.get("album")) != name_key(sample.get("album")):
            continue
        if name_key(track.get("albumArtist")) != name_key(sample.get("albumArtist")):
            continue
        if name_key(track.get("title")) == album:
            return True
    return False


def _fill_missing_composer(prepared):
    """A track exported without a composer tag keeps the composer of the same work beside it."""
    groups = {}
    for item in prepared:
        groups.setdefault((name_key(item["track"].get("album")), name_key(item["work"])), []).append(item)
    for items in groups.values():
        known = []
        for item in items:
            named = _composers_named(item["track"].get("composer"))
            if named:
                known.append(named[0][0])
        if len(set(known)) != 1:
            continue
        hint_key = known[0]
        hint = next(item for item in _CLASSICAL_COMPOSERS if item[0] == hint_key)
        for item in items:
            if not _composers_named(item["track"].get("composer")):
                item["track"]["_composer_hint"] = (hint[0], hint[1])


def _claim_single_work_albums(prepared):
    """Cues on an album that names exactly one work belong to that work.

    "Andante comodo" on "Symphony No. 9" is a movement. A piece on a gala,
    a retrospective or an album that names two works keeps its own title.
    """
    for item in prepared:
        album = item["track"].get("album") or ""
        if not _album_names_one_work(album) or _catalogue_in(item["work"]):
            continue
        cleaned = _clean_album_title(album)
        if not cleaned:
            continue
        item["work"] = _without_act(cleaned)
        item["movement"] = item["track"].get("title") or item["movement"]
        item["only"] = False
        item["head"] = None


def _join_shared_sections(prepared):
    """"Street Song I/II/III", and "Spring 1 … Winter 3", are one work's sections."""
    roman_groups = {}
    numbered = {}
    for item in prepared:
        album = name_key(item["track"].get("album"))
        artist = name_key(item["track"].get("albumArtist"))
        work = (item["work"] or "").strip()
        match = _ROMAN_SUFFIX.match(work)
        if match and not _catalogue_in(work) and _movement_head(work) is None:
            roman_groups.setdefault((album, artist, name_key(match.group("stem"))), []).append(item)
        if _NUMBERED_SECTION.match(work):
            numbered.setdefault((album, artist), []).append(item)
    for items in roman_groups.values():
        if len(items) < 2:
            continue
        items.sort(key=lambda item: (
            item["track"].get("discNumber") or 1,
            item["track"].get("trackNumber") or 10**9,
        ))
        discs = {item["track"].get("discNumber") or 1 for item in items}
        numbers = [item["track"].get("trackNumber") or 0 for item in items]
        contiguous = len(discs) == 1 and numbers == list(range(numbers[0], numbers[0] + len(numbers)))
        if not contiguous:
            continue
        stem = _ROMAN_SUFFIX.match(items[0]["work"].strip()).group("stem").strip()
        for item in items:
            item["work"] = stem
            item["movement"] = item["track"].get("title") or item["movement"]
            item["only"] = False
            item["head"] = None
    for items in numbered.values():
        if len(items) < 4:
            continue
        cleaned = _clean_album_title(items[0]["track"].get("album"))
        if not cleaned:
            continue
        for item in items:
            item["work"] = cleaned
            item["movement"] = item["track"].get("title") or item["movement"]
            item["only"] = False
            item["head"] = None


def _resolve_classical_identities(tracks):
    """Give every track a work title. Movement-only titles are regrouped by album order."""
    prepared = []
    for index, track in enumerate(tracks):
        title = (track.get("title") or "").strip()
        work_tag = (track.get("work") or "").strip()
        if _movement_head(work_tag) is not None and len(work_tag) < 48:
            work_tag = ""
        names = " ".join(
            track.get(field) or ""
            for field in ("composer", "artist", "albumArtist")
        )
        work, movement = _parse_work_movement(title, track.get("album"), work_tag, track.get("part"), names)
        head = _movement_head(title) if not work_tag and work == title else None
        prepared.append({
            "index": index,
            "track": track,
            "work": work,
            "movement": movement if movement else title,
            "head": head,
            "only": head is not None,
        })
    _inherit_catalogue_partner(prepared)
    _claim_single_work_albums(prepared)
    _join_shared_sections(prepared)
    _fill_missing_composer(prepared)

    by_disc = {}
    for item in prepared:
        if not item["only"]:
            continue
        track = item["track"]
        key = f"{name_key(track.get('album'))}\0{name_key(track.get('albumArtist'))}"
        by_disc.setdefault(key, []).append(item)

    by_album = {}
    for items in by_disc.values():
        items.sort(key=lambda item: (
            item["track"].get("discNumber") or 1,
            item["track"].get("trackNumber") or 10**9,
            item["index"],
        ))
        clusters = []
        current = []
        last = 0
        for item in items:
            index = item["head"][0]
            numbered_restart = index > 0 and last > 0 and index <= last
            if current and (numbered_restart or _opens_new_cycle(item["head"][1], current)):
                clusters.append(current)
                current = []
                last = 0
            current.append(item)
            if index > 0:
                last = index
        if current:
            clusters.append(current)
        if not clusters:
            continue
        sample = clusters[0][0]["track"]
        album_key = f"{name_key(sample.get('album'))}\0{name_key(sample.get('albumArtist'))}"
        by_album.setdefault(album_key, []).extend(clusters)

    resolved = {}
    for item in prepared:
        if not item["only"]:
            track = item["track"]
            comp_key, _label = _extract_composer(track)
            resolved[track["id"]] = {
                "work": item["work"],
                "movement": item["movement"],
                "key": _work_key(comp_key, item["work"]),
                "composer": None,
            }

    for clusters in by_album.values():
        clusters.sort(key=lambda cluster: (
            cluster[0]["track"].get("discNumber") or 1,
            cluster[0]["track"].get("trackNumber") or 10**9,
            cluster[0]["index"],
        ))
        total = len(clusters)
        for ordinal, cluster in enumerate(clusters, start=1):
            titles = [item["track"].get("title") or "" for item in cluster]
            first = cluster[0]["track"]
            subtitle = (first.get("discSubtitle") or "").strip()
            generic_sub = (
                not subtitle
                or _GENERIC_DISC.match(subtitle)
                or subtitle.lower() == (first.get("album") or "").strip().lower()
            )
            season = _season_name(titles)
            album = _clean_album_title(first.get("album"))
            disambiguate = False
            if season:
                title = season
            elif not generic_sub:
                title = subtitle
            elif total == 1 and album and not _COLLECTION_ALBUM.search(album) and not _album_title_is_also_a_piece(prepared, first):
                title = album
            elif _capriccio_name(titles):
                title = _capriccio_name(titles)
                disambiguate = True
            elif album:
                title = f"{album} · 第{ordinal}部"
                disambiguate = True
            else:
                title = f"第{ordinal}部"
                disambiguate = True
            composer = ("vivaldi", "维瓦尔第 · Antonio Vivaldi") if season else None
            comp_key = composer[0] if composer else _extract_composer(first)[0]
            key = _work_key(comp_key, title, first.get("album") or "", ordinal, disambiguate)
            for item in cluster:
                resolved[item["track"]["id"]] = {
                    "work": title,
                    "movement": item["track"].get("title") or item["movement"],
                    "key": key,
                    "composer": composer,
                }
    _apply_confirmed_releases(tracks, resolved)
    return resolved


# Published track lists for albums whose files omit the work name.
# Ranges are disc and track numbers on that release, checked against the label
# or Qobuz listing. They fill a missing work title; they do not invent one for
# an album that is not listed here.
_CONFIRMED_RELEASES = (
    ("Beethoven : 9 Symphonies (1963)", 1, 1, 4, "beethoven", "Symphony No. 1 in C major, Op. 21"),
    ("Beethoven : 9 Symphonies (1963)", 1, 5, 8, "beethoven", "Symphony No. 2 in D major, Op. 36"),
    ("Beethoven : 9 Symphonies (1963)", 2, 1, 4, "beethoven", 'Symphony No. 3 in E-flat major, Op. 55 "Eroica"'),
    ("Beethoven : 9 Symphonies (1963)", 2, 5, 8, "beethoven", "Symphony No. 4 in B-flat major, Op. 60"),
    ("Beethoven : 9 Symphonies (1963)", 3, 1, 4, "beethoven", "Symphony No. 5 in C minor, Op. 67"),
    ("Beethoven : 9 Symphonies (1963)", 3, 5, 9, "beethoven", 'Symphony No. 6 in F major, Op. 68 "Pastoral"'),
    ("Beethoven : 9 Symphonies (1963)", 4, 1, 4, "beethoven", "Symphony No. 7 in A major, Op. 92"),
    ("Beethoven : 9 Symphonies (1963)", 4, 5, 8, "beethoven", "Symphony No. 8 in F major, Op. 93"),
    ("Beethoven : 9 Symphonies (1963)", 5, 1, 5, "beethoven", 'Symphony No. 9 in D minor, Op. 125 "Choral"'),
    ("Brahms : The Four Symphonies", 1, 1, 4, "brahms", "Symphony No. 1 in C minor, Op. 68"),
    ("Brahms : The Four Symphonies", 1, 5, 8, "brahms", "Symphony No. 2 in D major, Op. 73"),
    ("Brahms : The Four Symphonies", 1, 9, 12, "brahms", "Symphony No. 3 in F major, Op. 90"),
    ("Brahms : The Four Symphonies", 1, 13, 16, "brahms", "Symphony No. 4 in E minor, Op. 98"),
    ("Tchaikovsky : Symphonies No. 1-6", 1, 1, 4, "tchaikovsky", 'Symphony No. 1 in G minor, Op. 13 "Winter Daydreams"'),
    ("Tchaikovsky : Symphonies No. 1-6", 1, 14, 17, "tchaikovsky", "Symphony No. 4 in F minor, Op. 36"),
    ("Tchaikovsky : Symphonies No. 1-6", 1, 27, 27, "tchaikovsky", "Capriccio italien, Op. 45"),
    ('Shostakovich: Symphonies Nos. 5, 8 & 9; Suite From "Hamlet"', 1, 1, 5, "shostakovich", "Symphony No. 9 in E-flat major, Op. 70"),
    ('Shostakovich: Symphonies Nos. 5, 8 & 9; Suite From "Hamlet"', 1, 6, 9, "shostakovich", "Symphony No. 5 in D minor, Op. 47"),
    ('Shostakovich: Symphonies Nos. 5, 8 & 9; Suite From "Hamlet"', 1, 17, 21, "shostakovich", "Symphony No. 8 in C minor, Op. 65"),
)

# Performers named on the release when a file only carries the conductor or one singer.
_RELEASE_CAST = {
    "Beethoven : 9 Symphonies (1963)": (
        ("Herbert von Karajan", "指挥"),
        ("Berliner Philharmoniker", "乐团"),
    ),
    "Brahms : The Four Symphonies": (
        ("Herbert von Karajan", "指挥"),
        ("Berliner Philharmoniker", "乐团"),
    ),
    "Tchaikovsky : Symphonies No. 1-6": (
        ("Herbert von Karajan", "指挥"),
        ("Berliner Philharmoniker", "乐团"),
    ),
    'Shostakovich: Symphonies Nos. 5, 8 & 9; Suite From "Hamlet"': (
        ("Andris Nelsons", "指挥"),
        ("Boston Symphony Orchestra", "乐团"),
    ),
}
_WORK_CAST = {
    ("Beethoven : 9 Symphonies (1963)", 'Symphony No. 9 in D minor, Op. 125 "Choral"'): (
        ("Gundula Janowitz", "演奏家"),
        ("Hilde Rössel-Majdan", "演奏家"),
        ("Waldemar Kmentt", "演奏家"),
        ("Walter Berry", "演奏家"),
        ("Wiener Singverein", "合唱团"),
    ),
}


def _composer_pair(key):
    for item_key, label, _aliases in _CLASSICAL_COMPOSERS:
        if item_key == key:
            return item_key, label
    return key, key


def _apply_confirmed_releases(tracks, resolved):
    table = {}
    for album, disc, start, end, composer, work in _CONFIRMED_RELEASES:
        table.setdefault(name_key(album), []).append((disc, start, end, composer, work))
    for track in tracks:
        ranges = table.get(name_key(track.get("album")))
        if not ranges:
            continue
        disc = int(track.get("discNumber") or 1)
        number = int(track.get("trackNumber") or 0)
        for spec_disc, start, end, composer, work in ranges:
            if disc == spec_disc and start <= number <= end:
                comp_key, comp_label = _composer_pair(composer)
                album_name = track.get("album") or ""
                cast = []
                for album, people in _RELEASE_CAST.items():
                    if name_key(album) == name_key(album_name):
                        cast.extend(people)
                for (album, titled), people in _WORK_CAST.items():
                    if titled == work and name_key(album) == name_key(album_name):
                        cast.extend(people)
                resolved[track.get("id")] = {
                    "work": work,
                    "movement": track.get("title") or "",
                    "key": _work_key(comp_key, work),
                    "composer": (comp_key, comp_label),
                    "performers": cast,
                }
                break


def _merge_performers(tagged, confirmed):
    """Release credits lead. A name already on the release is not repeated from the file."""
    out = []
    seen = set()
    for name, role in confirmed or ():
        key = name_key(name)
        if not key or key in seen:
            continue
        seen.add(key)
        out.append((key, name, role))
    for item in tagged:
        if item[0] in seen:
            continue
        seen.add(item[0])
        out.append(item)
    return out


def _performer_line(credits):
    names = [display_performer(name) for _key, name, _role in credits]
    if len(names) > 8:
        return " · ".join(names[:8]) + " 等"
    return " · ".join(names)


def _form_flags(text):
    folded = _ascii_fold(text)
    prelude = bool(re.search(r"\b(?:prelude|preludio|praeludium)\b", folded))
    fugue = bool(re.search(r"\b(?:fugue|fuga)\b", folded)) or "赋格" in (text or "")
    return prelude, fugue


def _is_prelude_fugue_pair(body, other):
    left_prelude, left_fugue = _form_flags(body)
    right_prelude, right_fugue = _form_flags(other)
    return (left_prelude and not left_fugue and right_fugue) or (
        left_fugue and not left_prelude and right_prelude
    )


def _inherit_catalogue_partner(prepared):
    """A bare Prelude inherits the BWV of the Fugue beside it, and the reverse.

    "Prelude" followed by "Fugue No. 2 in C Minor, BWV 847" is that prelude and
    fugue, not a leftover piece of the album's BWV range.
    """
    by_album = {}
    for item in prepared:
        track = item["track"]
        key = f"{name_key(track.get('album'))}\0{name_key(track.get('albumArtist'))}"
        by_album.setdefault(key, []).append(item)
    for items in by_album.values():
        items.sort(key=lambda item: (
            item["track"].get("discNumber") or 1,
            item["track"].get("trackNumber") or 10**9,
            item["index"],
        ))
        for index, item in enumerate(items):
            if not item["only"] or not item["head"] or item["head"][0] not in (0,):
                continue
            neighbors = []
            if index + 1 < len(items):
                neighbors.append(items[index + 1])
            if index > 0:
                neighbors.append(items[index - 1])
            for neighbor in neighbors:
                if neighbor["only"] or not _catalogue_in(neighbor["work"]):
                    continue
                if not _is_prelude_fugue_pair(item["head"][1] or "", neighbor["work"]):
                    continue
                work = neighbor["work"]
                body = _ascii_fold(item["head"][1] or "")
                if re.match(r"(?:prelude|preludio|praeludium)\b", body) and re.match(
                    r"(?:fugue|fuga)\b", _ascii_fold(work)
                ):
                    work = "Prelude and " + work
                    neighbor["work"] = work
                item["work"] = work
                item["movement"] = item["track"].get("title") or item["movement"]
                item["only"] = False
                item["head"] = None
                break


def _version_label(title):
    match = _VERSION_MARK.search(title or "")
    if not match:
        return ""
    return re.sub(r"\s+", " ", match.group(0).lower())


def _variation_cycles(group):
    """A variation set that starts again inside one album is another performance.

    The opening (Aria, Theme, Variation 1) returns after a later variation.
    "Aria da capo" closes the set and does not start a new one.
    """
    album = group[0].get("album") or ""
    sample = " ".join((track.get("title") or "") for track in group[:12])
    if not _VARIATION_WORD.search(album) and not _VARIATION_WORD.search(sample):
        return [1] * len(group)
    cycles = []
    cycle = 1
    seen_interior = False
    for track in group:
        title = _ascii_fold(track.get("title") or "")
        number = re.search(r"\b(?:variation|variatio)\s*(\d+)\b", title)
        interior = "da capo" in title or (number is not None and int(number.group(1)) > 1)
        opening = "da capo" not in title and bool(
            re.match(r"^(?:aria|theme|variatio(?:n)?\s*1)\b", title)
        )
        if opening and seen_interior:
            cycle += 1
            seen_interior = False
        cycles.append(cycle)
        if interior:
            seen_interior = True
    return cycles


def _performance_tokens(tracks):
    """A second complete performance in one album stays separate from the first.

    "(1955 Version)" and "(1981 Version)" are different recordings. Tracks
    without a marker take the version of the neighbouring track, but only
    inside the same variation cycle, so an unlabeled second performance does
    not inherit the first performance's year.
    """
    groups = {}
    for track in tracks:
        groups.setdefault(name_key(track.get("album")), []).append(track)
    tokens = {}
    for group in groups.values():
        group.sort(key=lambda track: (
            track.get("discNumber") or 1,
            track.get("trackNumber") or 10**9,
            track.get("id") or 0,
        ))
        cycles = _variation_cycles(group)
        labels = [_version_label(track.get("title")) for track in group]
        positions = {}
        for index, track in enumerate(group):
            positions.setdefault((track.get("discNumber") or 1, track.get("trackNumber") or 0), []).append(index)
        for indexes in positions.values():
            if len(indexes) < 2:
                continue
            if any(labels[index] for index in indexes) and any(not labels[index] for index in indexes):
                for index in indexes:
                    if not labels[index]:
                        labels[index] = "plain"
        for cycle in sorted(set(cycles)):
            indexes = [index for index, item in enumerate(cycles) if item == cycle]
            def same_disc(left, right):
                return (group[left].get("discNumber") or 1) == (group[right].get("discNumber") or 1)

            for pos in range(len(indexes) - 2, -1, -1):
                current, nxt = indexes[pos], indexes[pos + 1]
                if same_disc(current, nxt) and not labels[current] and labels[nxt]:
                    labels[current] = labels[nxt]
            for pos in range(1, len(indexes)):
                current, prev = indexes[pos], indexes[pos - 1]
                if same_disc(current, prev) and not labels[current] and labels[prev]:
                    labels[current] = labels[prev]
        repeated = max(cycles) > 1 if cycles else False
        for track, label, cycle in zip(group, labels, cycles):
            token = label
            if repeated:
                token = f"{label}\0cycle{cycle}" if label else f"cycle{cycle}"
            if token:
                tokens[track.get("id")] = token
    return tokens


def _composer_credit_in_text(text):
    """A composer credit leads the title. A surname inside the sentence does not.

    "Beethoven: Symphony No. 6" is Beethoven. "Szene am Bach" is a brook, not J. S. Bach.
    """
    raw = (text or "").strip()
    if not raw:
        return None
    folded = _ascii_fold(raw)
    best = None
    for key, label, tokens in _composer_folded():
        for token in tokens:
            if not token or (best and len(token) <= best[0]):
                continue
            if folded == token:
                best = (len(token), key, label)
                continue
            if not folded.startswith(token):
                continue
            rest = folded[len(token):]
            if not rest or rest[0].isalpha() or not re.match(r"^[\s:：,.\-–—]", rest):
                continue
            best = (len(token), key, label)
    if best:
        return best[1], best[2]
    return None


def _composers_named(text):
    found = []
    low = (text or "").lower()
    if not low:
        return found
    for key, label, aliases in _CLASSICAL_COMPOSERS:
        if any(alias in low for alias in aliases) and key not in {item[0] for item in found}:
            found.append((key, label))
    return found


def _extract_composer(track):
    """The composer written on the track beats a different name merely mentioned by the album."""
    tagged = (track.get("composer") or "").strip()
    titled = None
    for field in (track.get("title"), track.get("work")):
        titled = _composer_credit_in_text(field)
        if titled:
            break
    album_named = _composers_named(track.get("album"))
    album_hit = album_named[0] if len(album_named) == 1 and not _COLLECTION_ALBUM.search(track.get("album") or "") else None
    hint = track.get("_composer_hint")
    if hint and not tagged:
        titled_now = titled
        if titled_now is None:
            return hint
    if tagged:
        named = _composers_named(tagged)
        if len(named) > 1 and titled is None:
            return (named[0][0], "、".join(label.split(" · ")[0] for _key, label in named))
        if named:
            if titled and titled[0] != named[0][0]:
                return titled
            return named[0]
        if titled:
            return titled
        if album_hit:
            return album_hit
        head = split_artists(tagged)
        name = head[0] if head else tagged
        return (name_key(name) or "unknown", name)
    if titled:
        return titled
    artist_named = _composers_named(track.get("albumArtist"))
    if len(artist_named) == 1 and album_hit and artist_named[0][0] != album_hit[0]:
        return artist_named[0]
    if album_hit:
        return album_hit
    for field in (track.get("albumArtist"), track.get("artist")):
        named = _composers_named(field)
        if named:
            return named[0]
    credit = _album_composer_credit(track.get("album"))
    if credit:
        artist_named = _composers_named(track.get("albumArtist"))
        if len(artist_named) == 1 and artist_named[0][0] != credit[0]:
            return artist_named[0]
        return credit
    raw = (track.get("albumArtist") or track.get("artist") or "未知作曲家").strip()
    parts = split_artists(raw)
    name = parts[0] if parts else "未知作曲家"
    return (name_key(name) or "unknown", name)


def _extract_performers(track, composer_key):
    out = []
    seen = set()
    for credit in (track.get("artist") or "", track.get("albumArtist") or "", track.get("conductor") or "", track.get("ensemble") or ""):
        for name in split_artists(credit):
            hit = _match_classical_composer(name)
            if hit and hit[0] == composer_key:
                continue
            k = name_key(name)
            if not k or k in seen:
                continue
            seen.add(k)
            if _CLASSICAL_CHOIR.search(name):
                role = "合唱团"
            elif _CLASSICAL_ENSEMBLE.search(name):
                role = "乐团"
            elif _CONDUCTOR_HINT.search(name):
                role = "指挥"
            else:
                role = "演奏家"
            out.append((k, name, role))
    return out


def name_key(value):
    if not value:
        return ""
    folded = album_labels.to_simplified(unicodedata.normalize("NFKC", str(value)).strip())
    return _SPACES.sub(" ", folded).lower()


def split_artists(credit):
    if not credit or not str(credit).strip():
        return []
    names = []
    seen = set()
    for part in _ARTIST_SEP.split(str(credit).strip()):
        pieces = _CJK_COMMA.split(part) if _CJK.search(part) else [part]
        for piece in pieces:
            cleaned = _SPACES.sub(" ", piece.strip())
            if cleaned:
                key = name_key(cleaned)
                if key not in seen:
                    seen.add(key)
                    names.append(cleaned)
    return names


def _group_for(track, category):
    if category in (3, 4):
        return _groups_for(track, category)[0]
    album_artist = (track.get("albumArtist") or "").strip()
    if category == 1:
        album_raw = (track.get("album") or "").strip()
        if album_raw:
            detail = album_artist or (track.get("artist") or "").strip()
            return (name_key(album_raw) + "\u0000", album_raw, detail)
        label = "未知专辑"
        detail = album_artist or (track.get("artist") or "").strip()
        return ((label + "\u0000" + detail).lower(), label, detail)
    elif category == 5:
        label = track.get("genre") or "未知流派"
        detail = ""
    else:
        label = track.get("year") or "未知年份"
        detail = ""
    return ((label + "\u0000" + detail).lower(), label, detail)


def _album_display_artist(members, fallback=""):
    counts = {}
    labels = {}
    for m in members or ():
        raw = (m.get("albumArtist") or m.get("artist") or "").strip()
        if not raw:
            continue
        k = raw.lower()
        counts[k] = counts.get(k, 0) + 1
        if k not in labels:
            labels[k] = raw
    if not counts:
        return fallback
    ranked = sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))
    if len(ranked) == 1:
        return labels[ranked[0][0]]
    total = sum(counts.values())
    top_k, top_n = ranked[0]
    if top_n * 2 >= total:
        return labels[top_k]
    for va in ("various artists", "群星", "合辑"):
        if va in counts:
            return labels[va]
    if len(ranked) <= 3:
        return " / ".join(labels[k] for k, _ in ranked[:2])
    return f"{labels[top_k]} 等 {len(ranked)} 位艺人"


_REGION_GENRE_RULES = (
    (re.compile(r"华语|国语|粤语|闽南语|台语|民乐|古风|戏曲|中国|台湾|香港|内地|港台|mandopop|cantopop|c-pop|chinese", re.I), "华语/中国"),
    (re.compile(r"日本|日系|日语|动漫|二次元|j-?pop|j-?rock|anime|japanese|city\s*pop", re.I), "日本"),
    (re.compile(r"韩国|韩语|韩剧|k-?pop|k-?indie|korean", re.I), "韩国"),
    (re.compile(r"泰国|泰语|thai(?:land)?", re.I), "泰国"),
    (re.compile(r"印度|indian|bollywood", re.I), "印度"),
    (re.compile(r"北欧|冰岛|瑞典|挪威|丹麦|芬兰|nordic|iceland|swed|norw|danish|finnish", re.I), "北欧"),
    (re.compile(r"英伦|英国|britpop|british", re.I), "英国"),
    (re.compile(r"美国|美式|americana", re.I), "美国"),
    (re.compile(r"法国|法语|chanson|french", re.I), "法国"),
    (re.compile(r"德国|德语|krautrock|german", re.I), "德国"),
    (re.compile(r"意大利|italian", re.I), "意大利"),
    (re.compile(r"西班牙|拉丁|flamenco|spanish|latin|bossa\s*nova|brazil", re.I), "拉丁/西语"),
    (re.compile(r"俄罗斯|俄语|russian", re.I), "俄罗斯"),
)
_REGION_CREDIT_RULES = (
    (re.compile(r"冰岛|iceland|sigur\s*r[oó]s|bj[oö]rk|[oó]lafur\s*arnalds|m[uú]m\b", re.I), "北欧"),
    (re.compile(r"瑞典|挪威|丹麦|芬兰|r[oö]yksopp|opeth|kent\b|katatonia|wardruna|aurora\b|ef\b|pg\.lost", re.I), "北欧"),
    (re.compile(r"日本|tokyo|kyoto|osaka|japan|toe\b|mono\b|envy\b|lite\b|mouse on the keys|world'?s end girlfriend|久石让|坂本龙一|椎名林檎|宇多田光|米津玄师|中岛美雪|玉置浩二|松任谷由实", re.I), "日本"),
    (re.compile(r"韩国|seoul|korea|hyukoh|bts\b|blackpink|iu\b", re.I), "韩国"),
    (re.compile(r"[\u3040-\u30ff]"), "日本"),
    (re.compile(r"[\uac00-\ud7af]"), "韩国"),
    (re.compile(r"[\u0400-\u04ff]"), "俄语/东欧"),
)
_CJK_HAN_RE = re.compile(r"[\u4e00-\u9fff]")
_NORDIC_CHAR_RE = re.compile(r"[øæþðåØÆÞÐÅ]")
_LATIN_CHAR_RE = re.compile(r"[A-Za-z]")
_YEAR_4_RE = re.compile(r"(19\d{2}|20\d{2})")


def _infer_region(track):
    """Return explicit country/region if set, otherwise infer a clean region bucket."""
    if not isinstance(track, dict):
        return ""
    explicit = str(track.get("country") or track.get("region") or "").strip()[:64]
    if explicit:
        return explicit
    genre = str(track.get("genre") or "").strip()
    if genre:
        for pat, label in _REGION_GENRE_RULES:
            if pat.search(genre):
                return label
    artist_part = f"{track.get('albumArtist') or ''} {track.get('artist') or ''}".strip()
    album_part = str(track.get("album") or "").strip()
    title_part = str(track.get("title") or "").strip()
    credit_text = f"{artist_part} {album_part}".strip()
    for pat, label in _REGION_CREDIT_RULES:
        if pat.search(credit_text):
            return label
    # Check Japanese/Korean/Cyrillic scripts in title too (e.g. English artist name with Japanese title)
    if re.search(r"[\u3040-\u30ff]", title_part):
        return "日本"
    if re.search(r"[\uac00-\ud7af]", title_part):
        return "韩国"
    if re.search(r"[\u0400-\u04ff]", title_part):
        return "俄语/东欧"
    if _NORDIC_CHAR_RE.search(credit_text):
        return "北欧"
    if _CJK_HAN_RE.search(artist_part) or _CJK_HAN_RE.search(album_part) or _CJK_HAN_RE.search(title_part):
        return "华语/中国"
    if _LATIN_CHAR_RE.search(artist_part) or _LATIN_CHAR_RE.search(album_part) or _LATIN_CHAR_RE.search(title_part):
        return "欧美/国际"
    return ""


def _album_dominant_field(members, field):
    counts = {}
    labels = {}
    for m in members or ():
        val = str(m.get(field) or "").strip()
        if not val:
            continue
        k = val.lower()
        counts[k] = counts.get(k, 0) + 1
        if k not in labels:
            labels[k] = val
    if not counts:
        return ""
    top_k = max(counts.items(), key=lambda kv: (kv[1], -len(kv[0])))[0]
    return labels[top_k]


def _decade_of_year(year_str):
    m = _YEAR_4_RE.search(str(year_str or ""))
    if not m:
        return ""
    yr = int(m.group(1))
    if yr < 1970:
        return "1960s及以前"
    return f"{(yr // 10) * 10}s"


def _build_local_facets(tracks):
    """Precompute genre/country/artist/decade facet counts across standard (non-classical) tracks."""
    genre_tracks = {}
    genre_albums = {}
    genre_labels = {}
    empty_genre_count = 0

    country_tracks = {}
    country_albums = {}
    country_labels = {}

    artist_tracks = {}
    artist_meta = {}

    decade_tracks = {}

    for t in tracks:
        if _is_classical_mirror(t):
            continue
        alb_key = _group_for(t, 1)[0]

        g = str(t.get("genre") or "").strip()
        if g:
            gk = g.lower()
            genre_tracks[gk] = genre_tracks.get(gk, 0) + 1
            genre_albums.setdefault(gk, set()).add(alb_key)
            genre_labels.setdefault(gk, g)
        else:
            empty_genre_count += 1

        c = str(t.get("country") or "").strip()
        if c:
            ck = c.lower()
            country_tracks[ck] = country_tracks.get(ck, 0) + 1
            country_albums.setdefault(ck, set()).add(alb_key)
            country_labels.setdefault(ck, c)

        credit = (t.get("albumArtist") or t.get("artist") or "").strip()
        seen_a = set()
        for name in split_artists(credit):
            nk = name_key(name)
            if not nk or nk in seen_a:
                continue
            seen_a.add(nk)
            artist_tracks[nk] = artist_tracks.get(nk, 0) + 1
            if nk not in artist_meta:
                artist_meta[nk] = (name, album_labels.display_credit(name))

        dec = _decade_of_year(t.get("year") or "")
        if dec:
            decade_tracks[dec] = decade_tracks.get(dec, 0) + 1

    genres_out = [
        {"value": genre_labels[k], "label": genre_labels[k], "count": cnt, "albums": len(genre_albums.get(k, ()))}
        for k, cnt in sorted(genre_tracks.items(), key=lambda kv: (-kv[1], genre_labels[kv[0]].lower()))[:200]
    ]
    if empty_genre_count > 0:
        genres_out.append({"value": "__empty__", "label": "未分类流派", "count": empty_genre_count, "albums": 0})

    countries_out = [
        {"value": country_labels[k], "label": country_labels[k], "count": cnt, "albums": len(country_albums.get(k, ()))}
        for k, cnt in sorted(country_tracks.items(), key=lambda kv: (-kv[1], country_labels[kv[0]].lower()))[:60]
    ]

    artists_out = [
        {
            "value": artist_meta[k][0],
            "label": artist_meta[k][1],
            "search": f"{artist_meta[k][0]} {artist_meta[k][1]}".lower(),
            "count": cnt,
        }
        for k, cnt in sorted(artist_tracks.items(), key=lambda kv: (-kv[1], artist_meta[kv[0]][1].lower()))[:1000]
    ]

    decade_order = ["2020s", "2010s", "2000s", "1990s", "1980s", "1970s", "1960s及以前"]
    decades_out = [
        {"value": d, "label": d, "count": decade_tracks[d]}
        for d in decade_order
        if decade_tracks.get(d, 0) > 0
    ]
    return {
        "genres": genres_out,
        "countries": countries_out,
        "artists": artists_out,
        "decades": decades_out,
    }


def _groups_for(track, category):
    if category not in (3, 4):
        return [_group_for(track, category)]
    credit = track.get("artist", "") if category == 3 else track.get("albumArtist", "")
    names = split_artists(credit)
    if not names:
        names = ["未知艺人" if category == 3 else "未知专辑艺人"]
    return [(name_key(n) + "\u0000", n, "") for n in names]


def _in_group(track, group_key, category):
    return any(k == group_key for k, _, _ in _groups_for(track, category))


def _int_or(value, default=0):
    if isinstance(value, bool):
        return default
    if isinstance(value, int):
        return value
    if isinstance(value, str):
        head = value.split("/", 1)[0].strip()
        try:
            return int(head)
        except ValueError:
            return default
    return default


def _normalize_track(raw):
    if not isinstance(raw, dict):
        return None
    tid = raw.get("id")
    if type(tid) is not int:
        return None
    title = str(raw.get("title") or "")[:300]
    artist = str(raw.get("artist") or "")[:300]
    album = str(raw.get("album") or "")[:300]
    album_artist = str(raw.get("albumArtist") or raw.get("album_artist") or "")[:300]
    genre = str(raw.get("genre") or "")[:120]
    year = str(raw.get("year") or "")[:32]
    duration = max(0, _int_or(raw.get("duration"), 0))
    track_number = max(0, _int_or(raw.get("trackNumber", raw.get("track_number")), 0))
    disc_number = max(0, _int_or(raw.get("discNumber", raw.get("disc_number")), 0))
    lossless = bool(raw.get("lossless"))
    lyrics = str(raw.get("lyrics") or "none")[:32]
    audio_format = str(raw.get("audioFormat") or "")[:32]
    audio_badge = str(raw.get("audioBadge") or "")[:64]
    audio_summary = str(raw.get("audioSummary") or "")[:160]
    bit_depth = max(0, _int_or(raw.get("bitDepth"), 0))
    sample_rate = max(0, _int_or(raw.get("sampleRate"), 0))
    bitrate = max(0, _int_or(raw.get("bitrate"), 0))
    raw_classical = raw.get("classical")
    if isinstance(raw_classical, bool):
        classical = 1 if raw_classical else 0
    elif raw_classical in (0, 1):
        classical = int(raw_classical)
    else:
        classical = -1
    def _clip(key, limit):
        return str(raw.get(key) or "")[:limit]
    explicit_country = (_clip("country", 64) or _clip("region", 64)).strip()
    norm = {
        "id": tid,
        "title": title,
        "artist": artist,
        "album": album,
        "albumArtist": album_artist,
        "genre": genre,
        "countryExplicit": explicit_country,
        "country": explicit_country,
        "year": year,
        "duration": duration,
        "trackNumber": track_number,
        "discNumber": disc_number,
        "lossless": lossless,
        "lyrics": lyrics,
        "audioFormat": audio_format,
        "audioBadge": audio_badge,
        "audioSummary": audio_summary,
        "bitDepth": bit_depth,
        "sampleRate": sample_rate,
        "bitrate": bitrate,
        "classical": classical,
        "composer": _clip("composer", 300),
        "work": _clip("work", 300),
        "part": _clip("part", 300),
        "conductor": _clip("conductor", 300),
        "ensemble": _clip("ensemble", 300),
        "discSubtitle": _clip("discSubtitle", 300) or _clip("disc_subtitle", 300),
    }
    if not norm["country"]:
        norm["country"] = _infer_region(norm)
    return norm


def _album_artwork_token(art_secret, track):
    # Preserve artwork URLs already synced by existing devices.
    album = track.get("album") or "未知专辑"
    credit = track.get("albumArtist") or track.get("artist", "")
    album_key = (album + "\u0000" + credit).lower()
    digest = hmac.new(art_secret.encode("utf-8"), album_key.encode("utf-8"), hashlib.sha256).digest()
    return base64.urlsafe_b64encode(digest[:18]).decode("ascii")


def _to_remote_track(track, art_secret=""):
    cover = f"/artwork/m/{_album_artwork_token(art_secret, track)}.jpg" if art_secret else f"/api/artwork/{track['id']}"
    out = {
        "id": track["id"],
        "title": track["title"],
        "artist": album_labels.display_credit(album_labels.to_simplified(track["artist"])),
        "album": album_labels.display_album(
            album_labels.to_simplified(track["album"]),
            album_labels.to_simplified(track.get("albumArtist") or track.get("artist") or ""),
        ),
        "source": "本地音乐",
        "kind": "local",
        "cover": cover,
        "duration": track["duration"],
        "lyrics": track["lyrics"],
        "lossless": track["lossless"],
    }
    if track["trackNumber"] > 0:
        out["trackNumber"] = track["trackNumber"]
    if track["discNumber"] > 0:
        out["discNumber"] = track["discNumber"]
    if track["year"]:
        out["year"] = track["year"]
    if track["genre"]:
        out["genre"] = track["genre"]
    if track.get("country"):
        out["country"] = track["country"]
    if track["albumArtist"]:
        out["albumArtist"] = album_labels.display_credit(album_labels.to_simplified(track["albumArtist"]))
    if track.get("audioFormat"):
        out["audioFormat"] = track["audioFormat"]
    if track.get("audioBadge"):
        out["audioBadge"] = track["audioBadge"]
    if track.get("audioSummary"):
        out["audioSummary"] = track["audioSummary"]
    if track.get("bitDepth", 0) > 0:
        out["bitDepth"] = track["bitDepth"]
    if track.get("sampleRate", 0) > 0:
        out["sampleRate"] = track["sampleRate"]
    if track.get("bitrate", 0) > 0:
        out["bitrate"] = track["bitrate"]
    return out


class LibraryMirror:
    def __init__(self, db_path=":memory:", artwork_dir=None):
        self.db_path = str(db_path)
        if self.db_path != ":memory:":
            Path(self.db_path).parent.mkdir(parents=True, exist_ok=True)
            self.artwork_dir = Path(artwork_dir) if artwork_dir else Path(self.db_path).with_name("mirror_artwork")
            self.artwork_dir.mkdir(parents=True, exist_ok=True)
        else:
            self.artwork_dir = Path(artwork_dir) if artwork_dir else None
            if self.artwork_dir is not None:
                self.artwork_dir.mkdir(parents=True, exist_ok=True)
        self._mem_artworks = {}
        self.lock = threading.RLock()
        self.conn = sqlite3.connect(self.db_path, check_same_thread=False)
        self.conn.execute("PRAGMA journal_mode=WAL")
        self.conn.execute("PRAGMA synchronous=NORMAL")
        self.conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS mirror_devices (
                device_id TEXT PRIMARY KEY,
                revision TEXT NOT NULL,
                updated_at INTEGER NOT NULL,
                playlists_json TEXT NOT NULL,
                art_secret TEXT NOT NULL DEFAULT ''
            );
            CREATE TABLE IF NOT EXISTS mirror_tracks (
                device_id TEXT NOT NULL,
                ord INTEGER NOT NULL,
                id INTEGER NOT NULL,
                title TEXT NOT NULL,
                artist TEXT NOT NULL,
                album TEXT NOT NULL,
                album_artist TEXT NOT NULL,
                genre TEXT NOT NULL,
                year TEXT NOT NULL,
                duration INTEGER NOT NULL,
                track_number INTEGER NOT NULL,
                disc_number INTEGER NOT NULL,
                lossless INTEGER NOT NULL,
                lyrics TEXT NOT NULL,
                audio_format TEXT NOT NULL DEFAULT '',
                audio_badge TEXT NOT NULL DEFAULT '',
                audio_summary TEXT NOT NULL DEFAULT '',
                bit_depth INTEGER NOT NULL DEFAULT 0,
                sample_rate INTEGER NOT NULL DEFAULT 0,
                bitrate INTEGER NOT NULL DEFAULT 0,
                classical INTEGER NOT NULL DEFAULT -1,
                PRIMARY KEY (device_id, id)
            );
            CREATE INDEX IF NOT EXISTS idx_mirror_tracks_ord
                ON mirror_tracks(device_id, ord);
            CREATE TABLE IF NOT EXISTS mirror_artworks (
                token TEXT PRIMARY KEY,
                device_id TEXT NOT NULL,
                sample_track_id INTEGER NOT NULL,
                status INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_mirror_artworks_device
                ON mirror_artworks(device_id);
            """
        )
        # Migrate existing tables created before art_secret / audio spec columns existed.
        cols = {row[1] for row in self.conn.execute("PRAGMA table_info(mirror_devices)").fetchall()}
        if "art_secret" not in cols:
            self.conn.execute("ALTER TABLE mirror_devices ADD COLUMN art_secret TEXT NOT NULL DEFAULT ''")
        track_cols = {row[1] for row in self.conn.execute("PRAGMA table_info(mirror_tracks)").fetchall()}
        for col, ddl in (
            ("audio_format", "TEXT NOT NULL DEFAULT ''"),
            ("audio_badge", "TEXT NOT NULL DEFAULT ''"),
            ("audio_summary", "TEXT NOT NULL DEFAULT ''"),
            ("bit_depth", "INTEGER NOT NULL DEFAULT 0"),
            ("sample_rate", "INTEGER NOT NULL DEFAULT 0"),
            ("bitrate", "INTEGER NOT NULL DEFAULT 0"),
            ("classical", "INTEGER NOT NULL DEFAULT -1"),
            ("composer", "TEXT NOT NULL DEFAULT ''"),
            ("work", "TEXT NOT NULL DEFAULT ''"),
            ("part", "TEXT NOT NULL DEFAULT ''"),
            ("conductor", "TEXT NOT NULL DEFAULT ''"),
            ("ensemble", "TEXT NOT NULL DEFAULT ''"),
            ("disc_subtitle", "TEXT NOT NULL DEFAULT ''"),
            ("country", "TEXT NOT NULL DEFAULT ''"),
        ):
            if col not in track_cols:
                self.conn.execute(f"ALTER TABLE mirror_tracks ADD COLUMN {col} {ddl}")
        self.conn.commit()
        # In-memory cache: device_id -> {"rev", "art_secret", "tracks", "by_id", "search", "playlists", "playlist_names"}
        self._cache = {}
        self._known_art_tokens = {}

    def close(self):
        with self.lock:
            self.conn.close()

    def revision(self, device_id):
        with self.lock:
            cached = self._cache.get(device_id)
            if cached is not None:
                return cached["rev"]
            row = self.conn.execute(
                "SELECT revision FROM mirror_devices WHERE device_id = ?", (device_id,)
            ).fetchone()
            return row[0] if row else None

    def has_device(self, device_id):
        return self.revision(device_id) is not None

    def summary(self, device_id):
        with self.lock:
            cached = self._cache.get(device_id)
            if cached is not None:
                return {
                    "tracks": len(cached["tracks"]),
                    "albums": cached["album_count"],
                    "revision": cached["rev"],
                    "updatedAt": cached.get("updated_at", int(time.time())),
                }
            row = self.conn.execute(
                "SELECT revision, updated_at FROM mirror_devices WHERE device_id = ?", (device_id,)
            ).fetchone()
            if row is None:
                return None
            entry = self._load(device_id)
            return {"tracks": len(entry["tracks"]), "albums": entry["album_count"],
                    "revision": row[0], "updatedAt": row[1]}

    def needs_sync(self, device_id, device_rev):
        if not device_rev:
            return False
        return self.revision(device_id) != str(device_rev)

    def delete_device(self, device_id):
        with self.lock:
            self._cache.pop(device_id, None)
            self._known_art_tokens.pop(device_id, None)
            tokens = [
                row[0] for row in self.conn.execute(
                    "SELECT token FROM mirror_artworks WHERE device_id = ?", (device_id,)
                ).fetchall()
            ]
            for token in tokens:
                self._mem_artworks.pop(token, None)
                if self.artwork_dir is not None:
                    try:
                        (self.artwork_dir / f"{token}.jpg").unlink(missing_ok=True)
                    except OSError:
                        pass
            self.conn.execute("DELETE FROM mirror_artworks WHERE device_id = ?", (device_id,))
            self.conn.execute("DELETE FROM mirror_tracks WHERE device_id = ?", (device_id,))
            self.conn.execute("DELETE FROM mirror_devices WHERE device_id = ?", (device_id,))
            self.conn.commit()

    def lookup_artwork(self, token):
        """Return ('hit', bytes) | ('none', None) | ('miss', (device_id, track_id)) | (None, None)."""
        with self.lock:
            row = self.conn.execute(
                "SELECT device_id, sample_track_id, status, updated_at FROM mirror_artworks WHERE token = ?",
                (token,),
            ).fetchone()
            if row is None:
                return None, None
            device_id, track_id, status, updated_at = row
            if status == -1:
                # Retry negative-cached covers after 5 minutes so moved folders or transient SAF misses self-heal.
                if int(time.time()) - int(updated_at or 0) < 300:
                    return "none", None
                self.conn.execute("UPDATE mirror_artworks SET status = 0 WHERE token = ?", (token,))
                self.conn.commit()
            if status == 1:
                if self.artwork_dir is not None:
                    path = self.artwork_dir / f"{token}.jpg"
                    if path.is_file():
                        try:
                            return "hit", path.read_bytes()
                        except OSError:
                            pass
                elif token in self._mem_artworks:
                    return "hit", self._mem_artworks[token]
                # File missing on disk: reset to miss so it will be re-fetched cleanly.
                self.conn.execute("UPDATE mirror_artworks SET status = 0 WHERE token = ?", (token,))
                self.conn.commit()
            return "miss", (device_id, track_id)

    def store_artwork(self, token, jpeg_bytes):
        """Persist a fetched album cover (or negative-cache None when track has no cover)."""
        valid = (isinstance(jpeg_bytes, (bytes, bytearray))
                 and 0 < len(jpeg_bytes) <= MAX_MIRROR_ARTWORK
                 and bytes(jpeg_bytes).startswith(b"\xff\xd8\xff"))
        now = int(time.time())
        with self.lock:
            if valid:
                data = bytes(jpeg_bytes)
                if self.artwork_dir is not None:
                    fd, tmp = tempfile.mkstemp(dir=self.artwork_dir, prefix="art-", suffix=".tmp")
                    try:
                        with os.fdopen(fd, "wb") as fh:
                            fh.write(data)
                        os.chmod(tmp, 0o644)
                        os.replace(tmp, self.artwork_dir / f"{token}.jpg")
                    finally:
                        if os.path.exists(tmp):
                            os.unlink(tmp)
                else:
                    self._mem_artworks[token] = data
                self.conn.execute(
                    "UPDATE mirror_artworks SET status = 1, updated_at = ? WHERE token = ?",
                    (now, token),
                )
            else:
                self.conn.execute(
                    "UPDATE mirror_artworks SET status = -1, updated_at = ? WHERE token = ?",
                    (now, token),
                )
            self.conn.commit()

    def sync(self, device_id, revision, raw_tracks, raw_playlists=None, *, persist_tracks: bool = True):
        rev = str(revision or "").strip()
        if not rev or len(rev) > 128:
            raise ValueError("无效曲库版本号")
        if not isinstance(raw_tracks, list) or len(raw_tracks) > MAX_TRACKS:
            raise ValueError("曲库数据无效")
        tracks = []
        seen_ids = set()
        for item in raw_tracks:
            norm = _normalize_track(item)
            if norm is not None and norm["id"] not in seen_ids:
                seen_ids.add(norm["id"])
                tracks.append(norm)
        playlists = {}
        if isinstance(raw_playlists, dict):
            for name, ids in list(raw_playlists.items())[:MAX_PLAYLISTS]:
                if isinstance(name, str) and name.strip() and isinstance(ids, list):
                    playlists[name[:64]] = [tid for tid in ids if type(tid) is int and tid in seen_ids]
        now = int(time.time())

        # Resolve art_secret quickly under lock without holding lock during CPU-heavy indexing
        with self.lock:
            cached_prev = self._cache.get(device_id)
            if cached_prev and cached_prev.get("art_secret"):
                art_secret = cached_prev["art_secret"]
                dev_exists = True
            else:
                existing = self.conn.execute(
                    "SELECT art_secret FROM mirror_devices WHERE device_id = ?", (device_id,)
                ).fetchone()
                dev_exists = existing is not None
                art_secret = existing[0] if (existing and existing[0]) else secrets.token_urlsafe(18)

        # Compute artwork tokens + full in-memory search/album/facet cache OUTSIDE self.lock!
        album_samples = {}
        for t in tracks:
            tok = _album_artwork_token(art_secret, t)
            if tok not in album_samples:
                album_samples[tok] = t["id"]
        new_entry = self._build_cache_entry(rev, art_secret, tracks, playlists, updated_at=now)

        if persist_tracks:
            playlists_json = json.dumps(playlists, ensure_ascii=False, separators=(",", ":"))
            with self.lock:
                with self.conn:
                    self.conn.execute("DELETE FROM mirror_tracks WHERE device_id = ?", (device_id,))
                    self.conn.executemany(
                        """INSERT INTO mirror_tracks
                           (device_id, ord, id, title, artist, album, album_artist, genre, year,
                            duration, track_number, disc_number, lossless, lyrics,
                            audio_format, audio_badge, audio_summary, bit_depth, sample_rate, bitrate, classical,
                            composer, work, part, conductor, ensemble, disc_subtitle, country)
                           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        (
                            (
                                device_id, ord_i, t["id"], t["title"], t["artist"], t["album"],
                                t["albumArtist"], t["genre"], t["year"], t["duration"],
                                t["trackNumber"], t["discNumber"], 1 if t["lossless"] else 0, t["lyrics"],
                                t["audioFormat"], t["audioBadge"], t["audioSummary"],
                                t["bitDepth"], t["sampleRate"], t["bitrate"], t.get("classical", -1),
                                t.get("composer", ""), t.get("work", ""), t.get("part", ""),
                                t.get("conductor", ""), t.get("ensemble", ""), t.get("discSubtitle", ""),
                                t.get("countryExplicit", ""),
                            )
                            for ord_i, t in enumerate(tracks)
                        ),
                    )
                    self.conn.executemany(
                        """INSERT INTO mirror_artworks (token, device_id, sample_track_id, status, updated_at)
                           VALUES (?, ?, ?, 0, ?)
                           ON CONFLICT(token) DO UPDATE SET
                             sample_track_id=excluded.sample_track_id,
                             status=CASE WHEN mirror_artworks.status = -1 THEN 0 ELSE mirror_artworks.status END""",
                        ((tok, device_id, sample_id, now) for tok, sample_id in album_samples.items()),
                    )
                    self.conn.execute(
                        """INSERT INTO mirror_devices (device_id, revision, updated_at, playlists_json, art_secret)
                           VALUES (?, ?, ?, ?, ?)
                           ON CONFLICT(device_id) DO UPDATE SET
                             revision=excluded.revision,
                             updated_at=excluded.updated_at,
                             playlists_json=excluded.playlists_json,
                             art_secret=excluded.art_secret""",
                        (device_id, rev, now, playlists_json, art_secret),
                    )
                self._known_art_tokens[device_id] = set(album_samples.keys())
                self._cache[device_id] = new_entry
        else:
            # Fast in-memory mirror mode (used by NetworkLibraryStore where web_player.sqlite3 is already canonical):
            # Avoid rewriting 10k+ track rows to disk on every track ingest / favorite toggle; only persist new artwork tokens.
            with self.lock:
                known = self._known_art_tokens.get(device_id)
                if known is None:
                    known = {
                        row[0]
                        for row in self.conn.execute(
                            "SELECT token FROM mirror_artworks WHERE device_id = ?", (device_id,)
                        ).fetchall()
                    }
                    self._known_art_tokens[device_id] = known
                new_art = [
                    (tok, device_id, sample_id, now)
                    for tok, sample_id in album_samples.items()
                    if tok not in known
                ]
                if not dev_exists or new_art:
                    with self.conn:
                        if new_art:
                            self.conn.executemany(
                                """INSERT INTO mirror_artworks (token, device_id, sample_track_id, status, updated_at)
                                   VALUES (?, ?, ?, 0, ?)
                                   ON CONFLICT(token) DO UPDATE SET
                                     sample_track_id=excluded.sample_track_id,
                                     status=CASE WHEN mirror_artworks.status = -1 THEN 0 ELSE mirror_artworks.status END""",
                                new_art,
                            )
                        if not dev_exists:
                            self.conn.execute(
                                """INSERT OR IGNORE INTO mirror_devices (device_id, revision, updated_at, playlists_json, art_secret)
                                   VALUES (?, ?, ?, '{}', ?)""",
                                (device_id, rev, now, art_secret),
                            )
                    for tok, *_ in new_art:
                        known.add(tok)
                self._cache[device_id] = new_entry
        return {"ok": True, "revision": rev, "count": len(tracks)}

    @staticmethod
    def _build_cache_entry(rev, art_secret, tracks, playlists, updated_at=None):
        by_id = {t["id"]: t for t in tracks}
        search = [
            (
                f"{t['title']} {t['artist']} {t['album']} {t['albumArtist']} {t['genre']} {t.get('country', '')} "
                f"{t['year']} {_decade_of_year(t.get('year') or '')} "
                f"{t.get('composer', '')} {t.get('work', '')} "
                f"{album_labels.search_aliases(t['title'], t['artist'], t['album'], t['albumArtist'])}"
            ).lower()
            for t in tracks
        ]
        return {
            "rev": rev,
            "art_secret": art_secret,
            "updated_at": int(updated_at or time.time()),
            "tracks": tracks,
            "by_id": by_id,
            "album_count": len({_group_for(track, 1)[0] for track in tracks}),
            "search": search,
            "facets": _build_local_facets(tracks),
            "playlists": playlists,
            "playlist_names": list(playlists.keys()),
        }

    def album_cover_urls(self, device_id, track_ids):
        """Map the device's own track ids to their album's mirror cover (/artwork/m/<token>.jpg),
        which the relay can serve to viewers. Unknown ids are left out."""
        entry = self._load(device_id)
        if not entry or not entry.get("art_secret"):
            return {}
        by_id, secret = entry["by_id"], entry["art_secret"]
        out = {}
        for tid in track_ids:
            track = by_id.get(tid)
            if track is not None:
                out[tid] = f"/artwork/m/{_album_artwork_token(secret, track)}.jpg"
        return out

    def _load(self, device_id):
        with self.lock:
            cached = self._cache.get(device_id)
            if cached is not None:
                return cached
            meta = self.conn.execute(
                "SELECT revision, playlists_json, art_secret FROM mirror_devices WHERE device_id = ?",
                (device_id,),
            ).fetchone()
            if meta is None:
                return None
            rev, playlists_json, art_secret = meta
            if not art_secret:
                art_secret = secrets.token_urlsafe(18)
                self.conn.execute(
                    "UPDATE mirror_devices SET art_secret = ? WHERE device_id = ?", (art_secret, device_id)
                )
                self.conn.commit()
            rows = self.conn.execute(
                """SELECT id, title, artist, album, album_artist, genre, year,
                          duration, track_number, disc_number, lossless, lyrics,
                          audio_format, audio_badge, audio_summary, bit_depth, sample_rate, bitrate, classical,
                          composer, work, part, conductor, ensemble, disc_subtitle, country
                   FROM mirror_tracks WHERE device_id = ? ORDER BY ord ASC""",
                (device_id,),
            ).fetchall()
            tracks = []
            for r in rows:
                explicit_country = (r[25] or "").strip()
                t = {
                    "id": r[0], "title": r[1], "artist": r[2], "album": r[3],
                    "albumArtist": r[4], "genre": r[5], "year": r[6],
                    "duration": r[7], "trackNumber": r[8], "discNumber": r[9],
                    "lossless": bool(r[10]), "lyrics": r[11],
                    "audioFormat": r[12], "audioBadge": r[13], "audioSummary": r[14],
                    "bitDepth": r[15], "sampleRate": r[16], "bitrate": r[17],
                    "classical": r[18],
                    "composer": r[19] or "", "work": r[20] or "", "part": r[21] or "",
                    "conductor": r[22] or "", "ensemble": r[23] or "", "discSubtitle": r[24] or "",
                    "countryExplicit": explicit_country,
                    "country": explicit_country,
                }
                if not t["country"]:
                    t["country"] = _infer_region(t)
                tracks.append(t)
            try:
                playlists = json.loads(playlists_json)
                if not isinstance(playlists, dict):
                    playlists = {}
            except ValueError:
                playlists = {}
            entry = self._build_cache_entry(rev, art_secret, tracks, playlists)
            self._cache[device_id] = entry
            return entry

    def warm(self):
        """Build the classical catalogue before the first work is opened."""
        try:
            devices = [row[0] for row in self.conn.execute("SELECT device_id FROM mirror_devices")]
        except sqlite3.Error:
            return
        for device_id in devices:
            entry = self._load(device_id)
            if entry is not None:
                self._classical_index(entry)

    def query_local(self, device_id, command):
        entry = self._load(device_id)
        if entry is None:
            return None
        playlist = str(command.get("playlist") or "")[:64]
        query = str(command.get("query") or "").strip().lower()[:160]
        artist_filter = str(command.get("artist") or "").strip()[:160]
        genre_filter = str(command.get("genre") or "").strip()[:120]
        country_filter = str(command.get("country") or command.get("region") or "").strip()[:64]
        decade_filter = str(command.get("decade") or command.get("year") or "").strip()[:32]
        include_facets = bool(command.get("includeFacets"))
        category = _int_or(command.get("category"), 0)
        group_key = str(command.get("group") or "")
        sort = str(command.get("sort") or "")
        offset = max(0, min(_int_or(command.get("offset"), 0), 100_000))
        limit = max(1, min(_int_or(command.get("limit"), 50), 500))

        # 1. Source track list (playlist or full library)
        tokens = [tok for tok in query.split() if tok]
        if playlist:
            ids = entry["playlists"].get(playlist)
            if ids is None:
                tracks = []
            else:
                by_id = entry["by_id"]
                tracks = [by_id[tid] for tid in ids if tid in by_id]
            if tokens:
                tracks = [
                    t for t in tracks
                    if all(
                        tok in f"{t['title']} {t['artist']} {t['album']} {t['albumArtist']} {t['genre']} {t.get('country', '')} {t['year']} {_decade_of_year(t.get('year') or '')}".lower()
                        for tok in tokens
                    )
                ]
        elif tokens:
            search = entry["search"]
            tracks = [
                t for t, hay in zip(entry["tracks"], search)
                if not _is_classical_mirror(t) and all(tok in hay for tok in tokens)
            ]
        else:
            tracks = [t for t in entry["tracks"] if not _is_classical_mirror(t)]

        # 2. Multi-dimensional faceted filters (artist, genre, country/region, decade/year)
        if artist_filter:
            target = name_key(artist_filter)
            exact = []
            partial = []
            af_low = artist_filter.lower()
            for t in tracks:
                matched_exact = False
                matched_partial = False
                for cat in (3, 4):
                    for _, label, _ in _groups_for(t, cat):
                        disp = album_labels.display_credit(label)
                        if name_key(label) == target or name_key(disp) == target:
                            matched_exact = True
                            break
                        if af_low in label.lower() or af_low in disp.lower():
                            matched_partial = True
                    if matched_exact:
                        break
                if matched_exact:
                    exact.append(t)
                elif matched_partial:
                    partial.append(t)
            tracks = exact if exact else partial

        if genre_filter:
            if genre_filter == "__empty__":
                tracks = [t for t in tracks if not (t.get("genre") or "").strip()]
            else:
                g_low = genre_filter.lower()
                exact_g = [t for t in tracks if (t.get("genre") or "").strip().lower() == g_low]
                tracks = exact_g if exact_g else [t for t in tracks if g_low in (t.get("genre") or "").strip().lower()]

        if country_filter:
            c_low = country_filter.lower()
            exact_c = [t for t in tracks if (t.get("country") or "").strip().lower() == c_low]
            tracks = exact_c if exact_c else [t for t in tracks if c_low in (t.get("country") or "").strip().lower()]

        if decade_filter:
            if decade_filter.endswith("s") or decade_filter == "1960s及以前":
                tracks = [t for t in tracks if _decade_of_year(t.get("year") or "") == decade_filter]
            else:
                tracks = [t for t in tracks if decade_filter in str(t.get("year") or "")]

        # 3. Category grouping (1=album, 3=artist, 4=albumArtist, 5=genre, 6=year)
        if category == 1 or (3 <= category <= 6):
            if not group_key:
                grouped = {}
                for t in tracks:
                    for key, label, detail in _groups_for(t, category):
                        bucket = grouped.get(key)
                        if bucket is None:
                            bucket = [key, label, detail, []]
                            grouped[key] = bucket
                        bucket[3].append(t)
                def _shelf_key(group):
                    _key, label, detail, members = group
                    if category == 1:
                        raw_artist = album_labels.to_simplified(_album_display_artist(members, fallback=detail))
                        shown = album_labels.display_album(album_labels.to_simplified(label), raw_artist)
                        return (shown.lower(), album_labels.display_credit(raw_artist).lower())
                    return (album_labels.display_credit(album_labels.to_simplified(label)).lower(), detail.lower())

                sorted_groups = sorted(grouped.values(), key=_shelf_key)
                start = min(offset, len(sorted_groups))
                page_sz = max(1, min(limit, 120))
                end = min(start + page_sz, len(sorted_groups))
                result_groups = []
                for key, label, detail, members in sorted_groups[start:end]:
                    if category == 1:
                        raw_artist = album_labels.to_simplified(_album_display_artist(members, fallback=detail))
                        eff_detail = album_labels.display_credit(raw_artist)
                        label = album_labels.display_album(album_labels.to_simplified(label), raw_artist)
                    else:
                        eff_detail = detail
                        label = album_labels.display_credit(album_labels.to_simplified(label))
                    item = {"id": key, "title": label, "detail": eff_detail, "count": len(members)}
                    if members:
                        first = members[0]
                        item["artwork_id"] = first["id"]
                        tok = _album_artwork_token(entry["art_secret"], first)
                        item["cover"] = f"/artwork/m/{tok}.jpg"
                        year = next((m["year"] for m in members if m["year"]), "")
                        item["year"] = year
                        badge = next((m["audioBadge"] for m in members if m.get("audioBadge")), "")
                        if badge:
                            item["audioBadge"] = badge
                        if category == 1:
                            dom_genre = _album_dominant_field(members, "genre")
                            if dom_genre:
                                item["genre"] = dom_genre
                            dom_country = _album_dominant_field(members, "country")
                            if dom_country:
                                item["country"] = dom_country
                    result_groups.append(item)
                resp = {
                    "groups": result_groups,
                    "next": end if end < len(sorted_groups) else -1,
                    "total": len(sorted_groups),
                    "playlists": entry["playlist_names"],
                }
                if offset == 0 or include_facets:
                    resp["facets"] = entry.get("facets") or {}
                return resp
            tracks = [t for t in tracks if _in_group(t, group_key, category)]

        # 4. Sorting
        if sort and sort != "added":
            if sort == "artist":
                tracks.sort(key=lambda t: (t["artist"].lower(), t["title"].lower()))
            elif sort == "album":
                tracks.sort(key=lambda t: (t["album"].lower(), t["title"].lower()))
            else:
                tracks.sort(key=lambda t: t["title"].lower())
        elif category == 1 and group_key:
            tracks.sort(
                key=lambda t: (
                    t["discNumber"] if t["discNumber"] > 0 else 1,
                    t["trackNumber"] if t["trackNumber"] > 0 else 10**9,
                    t["title"].lower(),
                )
            )

        # 5. Pagination
        start = min(offset, len(tracks))
        end = min(len(tracks), start + limit)
        art_secret = entry["art_secret"]
        resp = {
            "tracks": [_to_remote_track(t, art_secret) for t in tracks[start:end]],
            "next": end if end < len(tracks) else -1,
            "total": len(tracks),
            "playlists": entry["playlist_names"],
        }
        if (offset == 0 and not group_key) or include_facets:
            resp["facets"] = entry.get("facets") or {}
        return resp

    @staticmethod
    def _cluster_classical_releases(raw_classical_tracks):
        """Deduplicate ghost copies (e.g. [Music 迁入]) and separate distinct recordings sharing an album title."""
        by_base = {}
        for t in raw_classical_tracks:
            bk = name_key(t.get("album")) or name_key(t.get("albumArtist") or t.get("artist") or "")
            by_base.setdefault(bk, []).append(t)

        clean_tracks = []
        release_key_by_id = {}
        for bk, tlist in by_base.items():
            subs = {}
            for t in tlist:
                sk = (name_key(t.get("albumArtist")), (t.get("year") or "").strip())
                subs.setdefault(sk, []).append(t)
            ordered_subs = sorted(subs.items(), key=lambda kv: (-len(kv[1]), kv[0][0], kv[0][1]))
            clusters = []
            for (_aa_k, yr), sub_tracks in ordered_subs:
                uniq = []
                seen_dt = set()
                for st in sub_tracks:
                    sig = (st["discNumber"] or 1, st["trackNumber"], name_key(st["title"]))
                    if st["trackNumber"] > 0 and sig in seen_dt:
                        continue
                    seen_dt.add(sig)
                    uniq.append(st)
                pos = {(st["discNumber"] or 1, st["trackNumber"]) for st in uniq if st["trackNumber"] > 0}
                best_cluster = None
                best_score = None
                for cl in clusters:
                    overlap = len(pos & cl["pos"])
                    if overlap >= 2:
                        continue
                    if overlap == 1 and yr and cl["yr"] and yr != cl["yr"]:
                        continue
                    year_penalty = 0 if (not yr or not cl["yr"] or yr == cl["yr"]) else 1
                    score = (overlap, year_penalty)
                    if best_score is None or score < best_score:
                        best_score = score
                        best_cluster = cl
                if best_cluster is not None:
                    for st in uniq:
                        sig = (st["discNumber"] or 1, st["trackNumber"], name_key(st["title"]))
                        if st["trackNumber"] > 0 and sig in best_cluster["sigs"]:
                            continue
                        best_cluster["sigs"].add(sig)
                        best_cluster["tracks"].append(st)
                        if st["trackNumber"] > 0:
                            best_cluster["pos"].add((st["discNumber"] or 1, st["trackNumber"]))
                else:
                    clusters.append({
                        "tracks": list(uniq),
                        "pos": set(pos),
                        "sigs": {(st["discNumber"] or 1, st["trackNumber"], name_key(st["title"])) for st in uniq},
                        "yr": yr,
                    })
            for c_idx, cl in enumerate(clusters):
                rkey = bk if c_idx == 0 else f"{bk}::{c_idx + 1}"
                for st in cl["tracks"]:
                    release_key_by_id[st["id"]] = rkey
                    clean_tracks.append(st)

        order_index = {t["id"]: i for i, t in enumerate(raw_classical_tracks)}
        clean_tracks.sort(key=lambda t: order_index.get(t["id"], 0))
        return clean_tracks, release_key_by_id

    @staticmethod
    def _concise_album_performers(credits, fallback=""):
        if not credits:
            return fallback
        role_rank = {"指挥": 0, "乐团": 1, "合唱团": 2, "演奏家": 3}
        ordered = sorted(credits, key=lambda item: role_rank.get(item[2], 9))
        names = []
        for _k, raw_name, _role in ordered:
            disp = display_performer(raw_name).split(" · ")[0].strip()
            if disp and disp not in names:
                names.append(disp)
            if len(names) >= 3:
                break
        if not names:
            return fallback
        out = " · ".join(names[:2])
        if len(credits) > 2:
            out += " 等"
        return out

    def _classical_index(self, entry):
        idx = entry.get("classical_index")
        if idx is not None:
            return idx
        art_secret = entry["art_secret"]
        with self.lock:
            art_status = {
                r[0]: r[1] for r in self.conn.execute("SELECT token, status FROM mirror_artworks").fetchall()
            }
        raw_classical = [t for t in entry["tracks"] if _is_classical_mirror(t)]
        classical_tracks, release_keys = self._cluster_classical_releases(raw_classical)
        identities = _resolve_classical_identities(classical_tracks)
        edition_tokens = _performance_tokens(classical_tracks)
        works_map = {}
        composers_map = {}
        performers_map = {}
        albums_map = {}

        for t in classical_tracks:
            ident = identities.get(t["id"]) or {}
            comp_key, comp_label = ident.get("composer") or _extract_composer(t)
            work_title = ident.get("work") or t["title"]
            mov_label = ident.get("movement") or t["title"]
            work_key = ident.get("key") or _work_key(comp_key, work_title)
            release_key = release_keys.get(t["id"]) or name_key(t.get("album")) or name_key(t.get("albumArtist") or t.get("artist") or "")
            album_key = release_key
            edition = edition_tokens.get(t.get("id"))
            if edition:
                album_key = f"{album_key}\0{edition}"
            tok = _album_artwork_token(art_secret, t)
            st_code = art_status.get(tok, 0)
            art_rank = 2 if st_code == 1 else (1 if st_code == 0 else 0)
            cover = f"/artwork/m/{tok}.jpg"
            perfs = _merge_performers(_extract_performers(t, comp_key), ident.get("performers"))
            perf_line = _performer_line(perfs) or (t["artist"] or t["albumArtist"] or t["album"])

            w = works_map.get(work_key)
            if w is None:
                w = {
                    "key": work_key,
                    "title": classical_catalogue.display_work(comp_key, work_title),
                    "sourceTitles": set(),
                    "composerKey": comp_key,
                    "composer": comp_label,
                    "cover": cover,
                    "artRank": art_rank,
                    "performances": {},
                    "performerKeys": set(),
                }
                works_map[work_key] = w
            w["sourceTitles"].add(work_title)
            if art_rank > w["artRank"]:
                w["cover"] = cover
                w["artRank"] = art_rank
            perf_bucket = w["performances"].get(album_key)
            if perf_bucket is None:
                perf_bucket = {
                    "album": t["album"] or "未知专辑",
                    "albumKey": release_key,
                    "performerLine": perf_line,
                    "editionMeta": " · ".join(x for x in (t["year"], t["album"], t.get("audioBadge")) if x),
                    "cover": cover,
                    "artRank": art_rank,
                    "tracks": [],
                    "duration": 0,
                    "performerKeys": set(),
                    "credits": [],
                }
                w["performances"][album_key] = perf_bucket
            elif art_rank > perf_bucket["artRank"]:
                perf_bucket["cover"] = cover
                perf_bucket["artRank"] = art_rank
            known = {item[0] for item in perf_bucket["credits"]}
            for item in perfs:
                if item[0] not in known:
                    perf_bucket["credits"].append(item)
                    known.add(item[0])
            perf_bucket["tracks"].append((t, mov_label))
            perf_bucket["duration"] += t["duration"]
            for pk, pname, prole in perfs:
                w["performerKeys"].add(pk)
                perf_bucket["performerKeys"].add(pk)
                pb = performers_map.get(pk)
                if pb is None:
                    pb = {"key": pk, "name": pname, "role": prole, "works": set(), "trackCount": 0}
                    performers_map[pk] = pb
                pb["works"].add(work_key)
                pb["trackCount"] += 1

            cb = composers_map.get(comp_key)
            if cb is None:
                cb = {
                    "key": comp_key,
                    "name": comp_label,
                    "cover": cover,
                    "artRank": art_rank,
                    "works": set(),
                    "trackCount": 0,
                }
                composers_map[comp_key] = cb
            elif art_rank > cb["artRank"]:
                cb["cover"] = cover
                cb["artRank"] = art_rank
            cb["works"].add(work_key)
            cb["trackCount"] += 1

            ab = albums_map.get(release_key)
            if ab is None:
                ab = {
                    "key": release_key,
                    "title": t["album"] or "未知专辑",
                    "composers": [],
                    "composerKeys": [],
                    "performerKeys": set(),
                    "performerLine": perf_line,
                    "year": t["year"] or "",
                    "audioBadge": t.get("audioBadge") or "",
                    "cover": cover,
                    "artRank": art_rank,
                    "works": set(),
                    "tracks": [],
                    "duration": 0,
                }
                albums_map[release_key] = ab
            elif art_rank > ab["artRank"]:
                ab["cover"] = cover
                ab["artRank"] = art_rank
            if not ab["year"] and t["year"]:
                ab["year"] = t["year"]
            if not ab["audioBadge"] and t.get("audioBadge"):
                ab["audioBadge"] = t["audioBadge"]
            if comp_label and comp_label not in ab["composers"]:
                ab["composers"].append(comp_label)
            if comp_key and comp_key not in ab["composerKeys"]:
                ab["composerKeys"].append(comp_key)
            for pk, _pn, _pr in perfs:
                ab["performerKeys"].add(pk)
            if perf_bucket["performerLine"]:
                ab["performerLine"] = perf_bucket["performerLine"]
            ab["works"].add(work_key)
            ab["tracks"].append((t, mov_label, w["title"], work_key))
            ab["duration"] += t["duration"]

        album_credits = {}
        for work in works_map.values():
            for key, performance in work["performances"].items():
                line = _performer_line(performance.get("credits") or [])
                if line:
                    performance["performerLine"] = line
                rel_key = performance.get("albumKey") or key.split("\0", 1)[0]
                bucket = album_credits.setdefault(rel_key, [])
                seen = {item[0] for item in bucket}
                for item in performance.get("credits") or ():
                    if item[0] not in seen:
                        bucket.append(item)
                        seen.add(item[0])
        for key, credits in album_credits.items():
            album = albums_map.get(key)
            if album is not None:
                concise = self._concise_album_performers(credits, album["performerLine"])
                if concise:
                    album["performerLine"] = concise

        # Finalize sorted lists
        works_list = []
        works_by_key = {}
        for w in works_map.values():
            perf_list = []
            for p in w["performances"].values():
                p["tracks"].sort(
                    key=lambda pair: (
                        pair[0]["discNumber"] if pair[0]["discNumber"] > 0 else 1,
                        pair[0]["trackNumber"] if pair[0]["trackNumber"] > 0 else 10**9,
                        pair[0]["title"].lower(),
                    )
                )
                perf_list.append(p)
            perf_list.sort(key=lambda p: (-len(p["tracks"]), p["album"].lower()))
            w["perfList"] = perf_list
            w["movementCount"] = len(perf_list[0]["tracks"]) if perf_list else 0
            w["versionCount"] = len(perf_list)
            w["performerLine"] = perf_list[0]["performerLine"] if perf_list else ""
            sources = " ".join(sorted(w.get("sourceTitles") or ()))
            originals = " ".join(
                name
                for performance in perf_list
                for _key, name, _role in performance.get("credits") or ()
            )
            w["searchHay"] = f"{w['composer']} {w['title']} {sources} {w['performerLine']} {originals}".lower()
            works_list.append(w)
            works_by_key[w["key"]] = w

        works_list.sort(key=lambda w: (-w["versionCount"], -w["movementCount"], w["title"].lower()))
        composers_list = sorted(
            [
                {
                    "key": c["key"],
                    "name": c["name"],
                    "cover": c["cover"],
                    "workCount": len(c["works"]),
                    "trackCount": c["trackCount"],
                }
                for c in composers_map.values()
            ],
            key=lambda c: (-c["trackCount"], -c["workCount"], c["name"].lower()),
        )
        performers_list = sorted(
            [
                {
                    "key": p["key"],
                    "name": display_performer(p["name"]),
                    "sourceName": p["name"],
                    "role": p["role"],
                    "workCount": len(p["works"]),
                    "trackCount": p["trackCount"],
                }
                for p in performers_map.values()
            ],
            key=lambda p: (-p["workCount"], -p["trackCount"], p["name"].lower()),
        )
        albums_list = []
        albums_by_key = {}
        for a in albums_map.values():
            a["tracks"].sort(
                key=lambda pair: (
                    pair[0]["discNumber"] if pair[0]["discNumber"] > 0 else 1,
                    pair[0]["trackNumber"] if pair[0]["trackNumber"] > 0 else 10**9,
                    pair[0]["title"].lower(),
                )
            )
            comp_str = " / ".join(c.split(" · ")[0] for c in a["composers"][:2])
            if len(a["composers"]) > 2:
                comp_str += " 等"
            item = {
                "key": a["key"],
                "title": a["title"],
                "composer": comp_str,
                "composerKey": a["composerKeys"][0] if a["composerKeys"] else "",
                "composerKeys": set(a["composerKeys"]),
                "performerKeys": a["performerKeys"],
                "performerLine": a["performerLine"],
                "year": a["year"],
                "audioBadge": a["audioBadge"],
                "cover": a["cover"],
                "workCount": len(a["works"]),
                "trackCount": len(a["tracks"]),
                "duration": a["duration"],
                "rawTracks": a["tracks"],
                "searchHay": f"{a['title']} {' '.join(a['composers'])} {a['performerLine']} {a['year']}".lower(),
            }
            albums_list.append(item)
            albums_by_key[item["key"]] = item
        albums_list.sort(key=lambda a: (a["title"].lower(), a["year"], -a["trackCount"]))

        idx = {
            "art_secret": art_secret,
            "track_count": len(classical_tracks),
            "works": works_list,
            "works_by_key": works_by_key,
            "composers": composers_list,
            "composers_by_key": {c["key"]: c for c in composers_list},
            "performers": performers_list,
            "performers_by_key": {p["key"]: p for p in performers_list},
            "albums": albums_list,
            "albums_by_key": albums_by_key,
        }
        entry["classical_index"] = idx
        return idx

    def query_classical(self, device_id, command):
        entry = self._load(device_id)
        if entry is None:
            return None
        idx = self._classical_index(entry)
        art_secret = idx["art_secret"]
        work_key = str(command.get("workKey") or "")
        album_key = str(command.get("albumKey") or "")
        composer_key = str(command.get("composerKey") or "")
        performer_key = str(command.get("performerKey") or "")
        tab = str(command.get("tab") or "")
        query = str(command.get("query") or "").strip().lower()[:160]

        def _fmt_track(t, mov_label, work_title="", w_key=""):
            rt = _to_remote_track(t, art_secret)
            rt["movementLabel"] = classical_catalogue.display_movement(mov_label)
            if work_title:
                rt["workTitle"] = work_title
            if w_key:
                rt["workKey"] = w_key
            return rt

        if album_key:
            a = idx["albums_by_key"].get(album_key) or idx["albums_by_key"].get(name_key(album_key))
            if a is None:
                return {"key": album_key, "title": "未找到专辑", "tracks": []}
            return {
                "key": a["key"],
                "title": a["title"],
                "composer": a["composer"],
                "composerKey": a.get("composerKey") or "",
                "performerLine": a["performerLine"],
                "year": a["year"],
                "audioBadge": a["audioBadge"],
                "cover": a["cover"],
                "workCount": a["workCount"],
                "duration": a["duration"],
                "tracks": [_fmt_track(t, ml, wt, wk) for t, ml, wt, wk in a["rawTracks"]],
            }

        if work_key:
            w = idx["works_by_key"].get(work_key)
            if w is None:
                return {"key": work_key, "title": "未找到作品", "composer": "", "performances": []}
            return {
                "key": w["key"],
                "title": w["title"],
                "composer": w["composer"],
                "performances": [
                    {
                        "album": p["album"],
                        "albumKey": p.get("albumKey") or name_key(p["album"]),
                        "performerLine": p["performerLine"],
                        "editionMeta": p["editionMeta"],
                        "duration": p["duration"],
                        "cover": p["cover"],
                        "tracks": [_fmt_track(t, ml) for t, ml in p["tracks"]],
                    }
                    for p in w["perfList"]
                ],
            }

        works = idx["works"]
        composers = idx["composers"]
        performers = idx["performers"]
        albums = idx["albums"]
        filter_title = ""

        if composer_key:
            works = [w for w in works if w["composerKey"] == composer_key]
            albums = [a for a in albums if composer_key in a["composerKeys"]]
            c = idx["composers_by_key"].get(composer_key)
            filter_title = c["name"] if c else composer_key
        elif performer_key:
            works = [w for w in works if performer_key in w["performerKeys"]]
            albums = [a for a in albums if performer_key in a["performerKeys"]]
            p = idx["performers_by_key"].get(performer_key)
            filter_title = p["name"] if p else performer_key

        if query:
            works = [w for w in works if query in w["searchHay"]]
            composers = [c for c in composers if query in c["name"].lower()]
            performers = [
                p for p in performers
                if query in p["name"].lower() or query in p.get("sourceName", "").lower() or query in p["role"].lower()
            ]
            albums = [a for a in albums if query in a["searchHay"]]

        # Only serialize the active view's payload so tab switches stay tiny (<30KB) and instant.
        need_works = bool(composer_key or performer_key or query or tab not in ("composers", "performers", "albums"))
        work_items = []
        if need_works:
            for w in works[:120]:
                primary = w["perfList"][0]["tracks"] if w["perfList"] else []
                work_items.append({
                    "key": w["key"],
                    "title": w["title"],
                    "composer": w["composer"],
                    "versionCount": w["versionCount"],
                    "movementCount": w["movementCount"],
                    "performerLine": w["performerLine"],
                    "cover": w["cover"],
                    "primaryTracks": [_fmt_track(t, ml) for t, ml in primary[:80]],
                })

        album_items = []
        if tab == "albums" or query or composer_key or performer_key:
            for a in albums:
                album_items.append({
                    "key": a["key"],
                    "title": a["title"],
                    "composer": a["composer"],
                    "composerKey": a.get("composerKey") or "",
                    "performerLine": a["performerLine"],
                    "year": a["year"],
                    "audioBadge": a["audioBadge"],
                    "cover": a["cover"],
                    "workCount": a["workCount"],
                    "trackCount": a["trackCount"],
                    "duration": a["duration"],
                })

        # Work-level shuffle: keep movements of each chosen work together in order, cap at 40 tracks.
        shuffled = []
        if works:
            pool = list(works[:200])
            random.shuffle(pool)
            for w in pool:
                if not w["perfList"]:
                    continue
                for t, ml in w["perfList"][0]["tracks"]:
                    shuffled.append(_fmt_track(t, ml))
                    if len(shuffled) >= 40:
                        break
                if len(shuffled) >= 40:
                    break

        return {
            "filterTitle": filter_title,
            "stats": {
                "works": len(works),
                "composers": len(composers),
                "performers": len(performers),
                "albums": len(albums),
                "tracks": idx["track_count"],
            },
            "composers": composers[:120] if (tab in ("", "composers") or query) else [],
            "performers": performers[:120] if (tab in ("", "performers") or query) else [],
            "albums": album_items,
            "works": work_items,
            "shuffledTracks": shuffled,
        }

    def query_lyrics_missing(self, device_id, command):
        entry = self._load(device_id)
        if entry is None:
            return None
        query = str(command.get("query") or "").strip().lower()[:160]
        offset = max(0, min(_int_or(command.get("offset"), 0), 100_000))
        without = [
            t for t in entry["tracks"]
            if t["lyrics"] == "none"
            and (not query or query in f"{t['title']} {t['artist']} {t['album']}".lower())
        ]
        start = min(offset, len(without))
        end = min(len(without), start + 50)
        art_secret = entry["art_secret"]
        return {
            "tracks": [_to_remote_track(t, art_secret) for t in without[start:end]],
            "next": end if end < len(without) else -1,
            "total": len(without),
        }
