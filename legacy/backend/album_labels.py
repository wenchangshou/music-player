"""Chinese labels for the local album shelf.

Keys stay the original tag text. These names are only substituted in query
results, so files, embedded tags, and download matching are unchanged.
"""

import ctypes
import re
import unicodedata

_SPACES = re.compile(r"\s+")


def to_simplified(value):
    """Fold traditional Chinese into simplified so both scripts share one name."""
    text = str(value or "")
    if not text or not re.search(r"[\u4e00-\u9fff]", text):
        return text
    try:
        converted = _opencc_t2s(text)
    except Exception:
        return text
    return converted or text


def _opencc_t2s(text):
    lib, handle = _opencc_state
    if lib is None:
        return text
    raw = text.encode("utf-8")
    ptr = lib.opencc_convert_utf8(handle, raw, len(raw))
    if not ptr:
        return text
    try:
        return ctypes.cast(ptr, ctypes.c_char_p).value.decode("utf-8")
    finally:
        lib.opencc_convert_utf8_free(ptr)


def _load_opencc():
    lib = ctypes.CDLL("libopencc.so.1.1")
    lib.opencc_open.restype = ctypes.c_void_p
    lib.opencc_open.argtypes = [ctypes.c_char_p]
    lib.opencc_convert_utf8.restype = ctypes.c_void_p
    lib.opencc_convert_utf8.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_size_t]
    lib.opencc_convert_utf8_free.argtypes = [ctypes.c_void_p]
    handle = lib.opencc_open(b"/usr/share/opencc/t2s.json")
    if not handle:
        raise OSError("opencc t2s")
    return lib, handle


try:
    _opencc_state = _load_opencc()
except Exception:
    _opencc_state = (None, None)


def _key(value):
    if not value:
        return ""
    folded = to_simplified(unicodedata.normalize("NFKC", str(value)).strip())
    return _SPACES.sub(" ", folded).lower()

# Romanized credits that already have a usual Chinese name in this library.
_ARTISTS = {
    "yo-yo ma": "马友友",
    "phil chang": "张宇",
    "joanna wang": "王若琳",
    "zhaoze": "沼泽",
    "hans zimmer": "汉斯·季默",
    "ennio morricone": "埃尼奥·莫里康内",
    "alexandre desplat": "亚历山大·德斯普拉",
    "justin hurwitz": "贾斯汀·赫维茨",
    "johann johannsson": "约翰·约翰森",
    "jóhann jóhannsson": "约翰·约翰森",
    "yann tiersen": "扬·蒂尔森",
    "queen": "皇后乐队",
    "secret garden": "神秘园",
    "various artists": "群星",
    "brad mehldau": "布拉德·梅尔道",
    "explosions in the sky": "天空爆炸",
    "god is an astronaut": "上帝是宇航员",
    "godspeed you! black emperor": "上帝保佑你，黑皇帝",
    "sigur rós": "席格若斯",
    "sigur ros": "席格若斯",
    "hammock": "哈莫克",
    "world's end girlfriend": "世界尽头女朋友",
    "mogwai": "莫格威",
    "caspian": "里海",
    "this will destroy you": "这将摧毁你",
    "balmorhea": "巴尔莫雷亚",
    "khruangbin": "克鲁昂宾",
    "kings of convenience": "便利之王",
    "do make say think": "做、说、想",
    "tortoise": "乌龟",
    "swans": "天鹅",
    "jambinai": "詹比奈",
    "faye wong": "王菲",
    "elephant gym": "大象体操",
    "khalil fong": "方大同",
    "lala hsu": "徐佳莹",
    "hanggai": "杭盖",
    "miserable faith": "痛仰",
    "fang dong de mao": "房东的猫",
    "adele": "阿黛尔",
    "coldplay": "酷玩乐队",
    "nirvana": "涅槃乐队",
    "linkin park": "林肯公园",
    "pink floyd": "平克·弗洛伊德",
    "talk talk": "谈话头",
    "jeff buckley": "杰夫·巴克利",
    "joe hisaishi": "久石让",
    "yanni": "雅尼",
    "nujabes": "努贾贝斯",
    "muddy waters": "马迪·沃特斯",
    "supertramp": "超级流浪汉",
    "ólafur arnalds": "奥拉维尔·阿纳尔兹",
    "olafur arnalds": "奥拉维尔·阿纳尔兹",
    "clint mansell": "克林特·曼塞尔",
    "65daysofstatic": "65天静电",
    "john williams": "约翰·威廉姆斯",
    "wu bai & china blue": "伍佰 & China Blue",
    "steve chou": "周传雄",
}

# (album artist key, album key) -> shelf title. Only titles with a settled Chinese name.
_ALBUMS = {
    ("phil chang", "da zhang fu"): "大丈夫",
    ("phil chang", "it's a long story"): "一言难尽",
    ("phil chang", "miracle"): "奇迹",
    ("phil chang", "reluctant to be lonely"): "不甘寂寞",
    ("phil chang", "ti shen"): "替身",
    ("phil chang", "yu i chih hsia"): "雨一直下",
    ("phil chang", "wen ku chih hsin, i ke jen te tien huang ti lao"): "温故知新 / 一个人的天荒地老",
    ("joanna wang", "start from here"): "从这里开始",
    ("secret garden", "songs from a secret garden"): "神秘园",
    ("secret garden", "white stones"): "白石",
    ("secret garden", "earthsongs"): "地球之歌",
    ("secret garden", "winter poem"): "冬日诗篇",
    ("secret garden", "once in a red moon"): "一轮红月",
    ("secret garden", "storyteller"): "说书人",
    ("hans zimmer", "interstellar (original motion picture soundtrack)"): "星际穿越",
    ("justin hurwitz", "la la land (original motion picture score)"): "爱乐之城",
    ("alexandre desplat", "harry potter and the deathly hallows, pt. 2 (original motion picture soundtrack)"): "哈利·波特与死亡圣器（下）",
    ("queen", "bohemian rhapsody"): "波西米亚狂想曲",
    ("johann johannsson", "arrival"): "降临",
    ("ennio morricone", "the legend of 1900 (original motion picture soundtrack)"): "海上钢琴师",
    ("yo-yo ma", "memoirs of a geisha"): "艺伎回忆录",
    ("yo-yo ma", "seven years in tibet"): "西藏七年",
    ("explosions in the sky", "lone survivor (original motion picture soundtrack)"): "孤独幸存者",
    ("various artists", "reply 1988 director's cut (original television soundtrack)"): "请回答1988 导演剪辑版",
    ("phil chang", "the sweetest man"): "男人的好",
    ("王菲", "mix & match"): "胡思乱想",
    ("王菲", "di-dar"): "菲靡靡之音",
    ("王菲", "coming home"): "归来",
    ("周传雄", "transfer"): "转移",
    ("周传雄", "dubbing"): "配音精选",
    ("周传雄", "loving u"): "爱你",
    ("zhaoze", "intoxicatingly lost"): "迷醉",
    ("伍佰 & china blue", "rang shui dao liu"): "让水倒流",
    ("fang dong de mao", "ling yi ge tian tang"): "另一个天堂",
    ("elephant gym", "underwater"): "水底",
    ("khalil fong", "dangerous world"): "危险世界",
    ("lala hsu", "lala hsu"): "徐佳莹",
    ("hanggai", "introducing hanggai"): "杭盖",
    ("miserable faith", "the music won't be stopped"): "不要停止我的音乐",
    ("邓紫棋", "xposed"): "曝光",
    ("陈奕迅", "stranger under my skin"): "皮下的陌生人",
    ("逃跑计划", "nothing beats like a heart"): "没有什么比得上一颗心",
    ("逃跑計劃", "nothing beats like a heart"): "没有什么比得上一颗心",
    ("花伦", "silver daydream"): "银色白日梦",
    ("达达乐队", "hello!"): "你好",
    ("达达乐队", "hello! (live)"): "你好（现场）",
    ("惘闻", "7 objects in another infinite space"): "另一个无限空间里的七个物件",
    ("沉默橙", "south lake"): "南湖",
    ("周深", "rubia (honkai impact 3rd impressions)"): "露比娅（崩坏3印象曲）",
    ("yann tiersen", "le fabuleux destin d'amélie poulain (bande originale du film)"): "天使艾米莉",
    ("nirvana", "nevermind"): "从不介意",
    ("linkin park", "meteora"): "流星圣殿",
    ("coldplay", "viva la vida or death and all his friends"): "生命万岁",
    ("jeff buckley", "grace"): "恩典",
    ("pink floyd", "meddle"): "迷航",
    ("adele", "21"): "21",
    ("muddy waters", "folk singer"): "民谣歌手",
    ("supertramp", "crime of the century (192khz / remastered)"): "世纪罪行",
    ("talk talk", "spirit of eden (remastered hi-res version)"): "伊甸园之灵",
    ("talk talk", "laughing stock"): "笑料",
    ("clint mansell", "the fountain ost"): "珍爱源泉",
    ("joe hisaishi", "piano stories ii -the wind of life-"): "钢琴故事Ⅱ：生命之风",
    ("grand theft auto vi", "grand theft auto vi: the album"): "侠盗猎车手VI",
    ("justin hurwitz", "la la land (original motion picture soundtrack)"): "爱乐之城",
    ("godspeed you! black emperor", "lift your skinny fists like antennas to heaven"): "把瘦拳头像天线一样举向天空",
    ("godspeed you! black emperor", "f♯ a♯ ∞"): "升F升A无限",
    ("godspeed you! black emperor", "f#a#∞ [1995-1997]"): "升F升A无限",
    ("explosions in the sky", "the earth is not a cold dead place"): "地球不是冰冷的死地",
    ("explosions in the sky", "all of a sudden i miss everyone"): "忽然我想念每一个人",
    ("explosions in the sky", "those who tell the truth shall die, those who tell the truth shall live forever"): "说真话的人会死，说真话的人得永生",
    ("sigur rós", "takk..."): "谢谢…",
    ("sigur rós", "takk... (20th anniversary remaster)"): "谢谢…",
    ("sigur rós", "ágætis byrjun"): "良好的开端",
    ("sigur rós", "átta"): "八",
    ("sigur rós", "( )"): "( )",
    ("kings of convenience", "quiet is the new loud"): "安静是新的喧哗",
    ("kings of convenience", "riot on an empty street"): "空街骚动",
    ("khruangbin", "con todo el mundo"): "与所有人一起",
    ("khruangbin", "the universe smiles upon you"): "宇宙对你微笑",
    ("the velvet underground", "the velvet underground & nico - 45th anniversary"): "地下丝绒与妮可",
    ("yo-yo ma", "songs of joy & peace"): "欢乐与和平之歌",
    ("yo-yo ma", "soul of the tango"): "探戈之魂",
    ("yo-yo ma", "appalachia waltz"): "阿巴拉契亚华尔兹",
    ("yo-yo ma", "appalachian journey"): "阿巴拉契亚之旅",
    ("yo-yo ma", "obrigado brazil"): "谢谢，巴西",
    ("yo-yo ma", "the goat rodeo sessions"): "山羊骑术聚会",
    ("yo-yo ma", "not our first goat rodeo"): "并非第一次山羊骑术",
    ("yo-yo ma", "silk road journeys - when strangers meet"): "丝路之旅：陌生人相遇",
    ("yo-yo ma", "yo-yo ma plays the music of john williams"): "马友友演奏约翰·威廉姆斯",
    ("yo-yo ma", "yo-yo ma plays the music of john williams ((remastered))"): "马友友演奏约翰·威廉姆斯",
    ("yo-yo ma", "anything goes"): "随心所欲",
    ("yo-yo ma", "enchantment"): "魅惑",
    ("yo-yo ma", "hush (remastered)"): "嘘",
    ("yo-yo ma", "japanese melodies"): "日本旋律",
    ("ennio morricone", "yo-yo ma plays ennio morricone"): "马友友演奏莫里康内",
    ("secret garden", "you raise me up (the orchestral music of secret garden)"): "你鼓舞了我",
    ("secret garden", "nocturne: the 25th anniversary collection"): "夜曲：二十五周年",
    ("secret garden", "dawn of a new century"): "新世纪的黎明",
    ("secret garden", "inside i'm singing"): "我在心里歌唱",
    ("secret garden", "just the two of us"): "只有我们两个",
    ("secret garden", "sacred night - the christmas album"): "神圣之夜",
    ("secret garden", "songs in the circle of time"): "时间之环",
}


def display_artist(name):
    text = (name or "").strip()
    if not text:
        return text
    return _ARTISTS.get(_key(text), text)


_STOP = {
    "a", "an", "the", "of", "in", "on", "at", "to", "for", "and", "or", "but",
    "from", "with", "by", "as", "is", "are", "was", "were", "be", "am",
    "my", "your", "our", "their", "its", "it", "i", "you", "we", "they", "them", "me", "us",
    "this", "that", "not", "no", "if", "into", "over", "out", "up",
}
_WORDS = {
    "all": "一切", "song": "歌", "songs": "歌曲", "love": "爱", "live": "现场",
    "soundtrack": "原声", "original": "原版", "motion": "电影", "picture": "电影",
    "edition": "版", "remastered": "重制", "remaster": "重制", "anniversary": "周年",
    "one": "一", "sun": "太阳", "die": "死", "new": "新", "time": "时间", "will": "将",
    "hymn": "圣歌", "hymns": "圣歌", "wind": "风", "music": "音乐", "more": "更多",
    "light": "光", "home": "家", "now": "此刻", "version": "版", "young": "年轻",
    "never": "永不", "two": "二", "who": "谁", "vol": "卷", "dawn": "黎明",
    "digital": "数字", "earth": "地球", "there": "那里", "last": "最后", "come": "来",
    "end": "终结", "truth": "真相", "nothing": "无", "tomorrow": "明天", "album": "专辑",
    "here": "这里", "lost": "迷失", "sing": "歌唱", "goat": "山羊", "rodeo": "骑术",
    "red": "红", "moon": "月", "soul": "灵魂", "seven": "七", "silver": "银",
    "secret": "秘密", "under": "在…下", "take": "带走", "care": "保重", "plays": "演奏",
    "another": "另一个", "melting": "融化", "below": "之下", "sky": "天空",
    "violent": "暴烈", "bright": "明亮", "wild": "荒野", "silent": "寂静",
    "remixes": "混音", "sudden": "突然", "miss": "想念", "everyone": "每一个人",
    "american": "美国", "netflix": "网飞", "waltz": "华尔兹", "journey": "旅程",
    "sea": "海", "road": "路", "house": "屋", "go": "走", "television": "电视",
    "heavy": "沉重", "living": "生活", "cold": "冷", "coming": "到来",
    "century": "世纪", "world": "世界", "departure": "离去", "story": "故事",
    "stories": "故事", "eternal": "永恒", "oblivion": "遗忘", "flight": "飞行",
    "long": "长", "first": "第一", "void": "虚空", "ghost": "鬼魂", "ghosts": "鬼魂",
    "tapes": "磁带", "give": "给予", "death": "死亡", "happy": "快乐", "hello": "你好",
    "horse": "马", "horses": "马", "immortal": "不朽", "leave": "离开", "place": "地方",
    "japanese": "日本", "land": "大地", "film": "电影", "life": "生命", "like": "如同",
    "others": "他人", "part": "部分", "night": "夜", "notes": "笔记", "once": "一次",
    "common": "共同", "pebbles": "卵石", "thailand": "泰国", "originals": "原作",
    "artifacts": "文物", "psychedelic": "迷幻", "era": "时代", "darkness": "黑暗",
    "requiem": "安魂", "summer": "夏", "garden": "园", "joy": "欢乐", "peace": "和平",
    "fire": "火", "beginning": "开始", "best": "最佳", "sessions": "现场辑",
    "white": "白", "those": "那些", "tell": "诉说", "shall": "将", "transition": "过渡",
    "friends": "朋友", "winter": "冬", "yes": "是", "mountain": "山", "lune": "月",
    "objects": "物件", "infinite": "无限", "space": "空间", "fear": "恐惧",
    "gaze": "凝视", "among": "之中", "snowman": "雪人", "plea": "恳求", "single": "单曲",
    "flower": "花", "thousand": "千", "leaves": "叶", "about": "关于", "above": "之上",
    "age": "时代", "fifth": "第五", "lights": "灯", "hairy": "毛茸茸", "drooling": "流涎",
    "alps": "阿尔卑斯", "primeval": "原始", "series": "剧集", "empire": "帝国",
    "animals": "动物", "language": "语言", "ants": "蚂蚁", "anything": "任何事",
    "goes": "都行", "arrival": "降临", "continues": "延续", "please": "请",
    "assassins": "刺客", "asunder": "崩裂", "sweet": "甜美", "other": "其他",
    "distress": "苦楚", "distance": "距离", "aura": "光环", "avoid": "避开",
    "awaking": "唤醒", "centuries": "世纪", "away": "远离", "before": "以前",
    "berlin": "柏林", "better": "更好", "beyond": "超越", "big": "大", "public": "公共",
    "blazing": "燃烧", "fires": "火焰", "helicopters": "直升机", "newspaper": "报纸",
    "war": "战争", "going": "进行", "marching": "行进", "boots": "靴子",
    "bohemian": "波西米亚", "rhapsody": "狂想曲", "calendar": "日历", "calm": "平静",
    "courtship": "求爱", "ceremonies": "仪式", "chasing": "追逐", "after": "之后",
    "shadows": "影子", "china": "中国", "gate": "门", "classical": "古典", "works": "作品",
    "codename": "代号", "constellations": "星座", "cowards": "懦夫", "crime": "罪行",
    "pop": "流行", "dangerous": "危险", "dialogues": "对白", "dive": "下潜",
    "dots": "点", "loops": "环", "drunk": "醉", "star": "星", "stars": "星",
    "dry": "干", "stone": "石", "feed": "饲料", "dust": "尘", "disquiet": "不安",
    "elsewhere": "别处", "embers": "余烬", "enchantment": "魅惑", "ending": "结局",
    "enjoy": "享受", "bliss": "极乐", "enter": "进入", "epitaph": "墓志",
    "everlasting": "永恒", "every": "每一", "far": "远", "refuge": "避难",
    "field": "田野", "reeds": "芦苇", "finally": "终于", "folk": "民谣", "singer": "歌手",
    "parents": "父母", "fragments": "碎片", "prayer": "祈祷", "gap": "缝隙",
    "clouds": "云", "beauty": "美", "god": "上帝", "astronaut": "宇航员",
    "greater": "更大", "purpose": "目的", "people": "人们", "hardcore": "硬核",
    "wave": "浪潮", "hex": "符咒", "hibernation": "冬眠", "higher": "更高",
    "velocity": "速度", "highway": "公路", "rider": "骑手", "hold": "握住",
    "alone": "独自", "how": "多么", "strange": "奇怪", "innocence": "纯真",
    "wonderland": "奇境", "hush": "嘘", "could": "能够", "hope": "希望", "some": "一些",
    "safe": "安全", "silence": "寂静", "yearn": "渴望", "inside": "内心",
    "singing": "歌唱", "interstellar": "星际", "introducing": "介绍",
    "melodies": "旋律", "just": "只是", "key": "钥匙", "tour": "巡演", "special": "特别",
    "score": "配乐", "laughing": "笑", "lift": "举起", "skinny": "瘦", "fists": "拳头",
    "antennas": "天线", "heaven": "天空", "hell": "地狱", "festival": "音乐节",
    "lone": "孤独", "survivor": "幸存者", "changes": "变化", "shadow": "影子",
    "loving": "爱着", "many": "许多", "nights": "夜", "maybe": "也许", "millions": "百万",
    "miracle": "奇迹", "mirror": "镜", "mirrored": "镜像", "mix": "混合", "match": "搭配",
    "mourning": "哀悼", "golden": "金色", "morning": "早晨", "bonus": "附赠",
    "track": "曲", "beast": "野兽", "desired": "渴望的", "happiness": "幸福",
    "natural": "自然", "swim": "泳", "nocturne": "夜曲", "collection": "合集",
    "north": "北方", "wonder": "惊奇", "future": "未来", "synthesis": "综合",
    "beats": "节拍", "heart": "心", "cities": "城市", "nowhere": "无处",
    "oath": "誓言", "ocean": "海洋", "minds": "心智", "off": "离开", "beaten": "踏过",
    "path": "小径", "circles": "圆", "boundary": "边界", "glad": "乐意",
    "service": "效劳", "moment": "片刻", "step": "步", "ordinary": "平凡",
    "landscape": "风景", "origins": "起源", "nature": "自然", "piano": "钢琴",
    "pacific": "太平洋", "atlantic": "大西洋", "pilgrimage": "朝圣",
    "playback": "回放", "poverty": "贫困", "prince": "王子", "avalanche": "雪崩",
    "quiet": "安静", "loud": "喧哗", "raising": "提高", "voice": "声音",
    "trying": "试图", "stop": "停止", "echo": "回声", "rave": "锐舞", "rays": "光线",
    "forest": "森林", "reluctant": "不愿", "lonely": "寂寞", "reply": "回答",
    "cut": "剪辑", "resistance": "抵抗", "blessing": "祝福", "reverie": "遐想",
    "riot": "骚动", "empty": "空", "street": "街", "rivers": "河流", "arms": "臂弯",
    "rock": "摇滚", "action": "行动", "rope": "绳", "sacred": "神圣",
    "christmas": "圣诞", "sacrifice": "牺牲", "isolation": "孤立", "idiots": "白痴",
    "days": "日", "noir": "黑", "years": "年", "tibet": "西藏", "shelter": "庇护",
    "shoulders": "肩", "giants": "巨人", "silk": "丝", "journeys": "旅程",
    "when": "当", "strangers": "陌生人", "meet": "相遇", "apples": "苹果",
    "daydream": "白日梦", "sixty": "六十", "herd": "群", "smile": "微笑",
    "angel": "天使", "solace": "慰藉", "someone": "某人", "circle": "环",
    "tango": "探戈", "elements": "元素", "south": "南", "lake": "湖",
    "spirit": "精神", "eden": "伊甸", "standards": "标准", "start": "开始",
    "station": "车站", "city": "城", "iceberg": "冰山", "storyteller": "说书人",
    "stranger": "陌生人", "skin": "皮肤", "stubborn": "固执", "persistent": "持续",
    "illusions": "幻象", "suffering": "受苦", "rain": "雨", "templates": "模板",
    "four": "四", "trees": "树", "bad": "坏", "year": "年", "release": "发行",
    "bones": "骨", "dying": "垂死", "burning": "燃烧", "wall": "墙", "task": "任务",
    "dead": "死", "fall": "坠落", "math": "数学", "throats": "喉", "thaw": "解冻",
    "fountain": "喷泉", "hawk": "鹰", "howling": "嚎叫", "studies": "研究",
    "king": "王", "legend": "传奇", "mantle": "斗篷", "project": "计划",
    "bowl": "碗", "stopped": "停止", "rabbit": "兔", "hunts": "猎", "tigers": "虎",
    "rescue": "救援", "bells": "钟", "second": "第二", "moonrise": "月升",
    "seer": "先知", "sweetest": "最甜蜜", "man": "人", "universe": "宇宙",
    "smiles": "微笑", "upon": "向", "birch": "桦", "wilderness": "荒野",
    "woods": "树林", "know": "知道", "forever": "永远", "kind": "仁慈",
    "whom": "谁", "concern": "关心", "transfer": "转移", "balance": "平衡",
    "triumph": "胜利", "disaster": "灾难", "tunnel": "隧道", "blanket": "毯",
    "hunters": "猎人", "tree": "树", "undertone": "底色", "underwater": "水底",
    "waiting": "等待", "sunrise": "日出", "waking": "苏醒", "season": "季",
    "walking": "行走", "cloud": "云", "deep": "深", "flag": "旗", "shined": "照耀",
    "burns": "燃烧", "returns": "归来", "stones": "石", "enough": "足够",
    "takes": "带走", "country": "乡村", "poem": "诗", "good": "好", "raise": "升起",
    "orchestral": "管弦", "history": "历史", "rust": "锈", "team": "团队",
    "zenith": "天顶", "nostalgic": "怀旧", "have": "已经", "escaped": "逃脱",
    "weight": "重量", "dark": "黑暗", "cold": "寒冷", "dead": "死寂",
    "everyone": "所有人", "sudden": "忽然", "miss": "思念", "truth": "真话",
    "live": "活", "forever": "永远", "shall": "必将", "tell": "讲述",
    "who": "那些", "those": "那些", "place": "所在",
    "real": "真正", "man": "男人", "goodness": "好处", "early": "尽早",
    "possible": "可能", "director": "导演", "impact": "冲击", "impressions": "印象",
    "honkai": "崩坏", "third": "第三", "pt": "部", "deluxe": "豪华",
    "international": "国际", "bonus": "附赠", "hires": "高解析", "hi": "高",
    "res": "解析", "only": "仅", "digital": "数字", "remix": "混音",
    "anniversary": "周年", "remastered": "重制版", "live": "现场",
    "soundtrack": "原声带", "score": "配乐", "ost": "原声",
    "netflix": "网飞", "film": "电影", "series": "剧集", "public": "公共",
    "television": "电视", "original": "原创", "motion": "动态", "picture": "影像",
    "th": "届", "vol": "卷", "ep": "迷你专辑",
    "and": "与", "of": "的", "the": "",
    "canopy": "树冠", "requiem": "安魂曲", "north": "北方",
    "departure": "告别", "songs": "歌集", "notes": "札记",
    "for": "为", "synthesis": "综合体", "templates": "模板",
    "mimesis": "模仿", "metamorphosis": "变形", "journey": "旅程",
    "studies": "研究", "common": "共同", "task": "任务",
    "dust": "尘埃", "disquiet": "不安", "waking": "醒来",
    "season": "季节", "tertia": "第三", "circles": "圆圈",
    "four": "四棵", "trees": "树", "parents": "双亲",
    "hymn": "颂歌", "immortal": "不朽", "wind": "风",
    "nowhere": "无处", "now": "此刻", "here": "此处",
    "oath": "誓约", "one": "一", "step": "步", "more": "再",
    "you": "你", "die": "死去", "pilgrimage": "朝圣",
    "soul": "灵魂", "rays": "射线", "darkness": "黑暗",
    "hell": "地狱", "last": "最后", "dawn": "黎明",
    "snowdrop": "雪滴", "under": "在", "pipal": "菩提",
    "walking": "行走", "cloud": "云", "deep": "深", "red": "红",
    "sky": "天", "flag": "旗帜", "fluttered": "飘扬", "shined": "照耀",
    "there": "在", "you": "你", "are": "在",
    "for": "给", "long": "漫长", "tomorrow": "明天",
    "everything": "一切", "nothing": "虚无", "void": "虚无",
    "love": "爱", "kenotic": "虚己", "nevertheless": "尽管如此",
    "mysterium": "奥秘", "silencia": "寂静", "universalis": "普遍",
    "maybe": "也许", "they": "他们", "sing": "歌唱",
    "raising": "抬高", "voice": "嗓音", "trying": "试图",
    "stop": "止住", "echo": "回声", "chasing": "追逐",
    "after": "追随", "shadows": "阴影", "living": "共存",
    "ghosts": "鬼魂", "elsewhere": "他处", "from": "来自",
    "second": "第二次", "coming": "降临", "was": "是",
    "moonrise": "月出", "oblivion": "遗忘", "hymns": "颂歌",
    "departure": "离歌", "everything": "万物", "nothing": "空无",
    "all": "全部", "wild": "野", "silent": "静",
    "rivers": "河", "arms": "臂", "constellations": "星座",
    "about": "关于", "more": "更多", "who": "你",
    "enough": "不够", "melting": "融化", "snowman": "雪人",
    "leave": "留", "me": "我", "no": "没有", "light": "光",
    "mirror": "镜子", "ether": "以太", "seven": "七",
    "summer": "夏日", "days": "天", "noir": "黑色",
    "someone": "某人", "whom": "谁", "may": "可能",
    "concern": "关心", "undertone": "低音", "waiting": "等候",
    "sunrise": "日出", "above": "之上", "earth": "大地",
    "below": "之下", "sky": "天空", "forest": "红森林",
    "bones": "骸骨", "dying": "垂死", "world": "世界",
    "hibernation": "蛰伏", "they'll": "他们会", "come": "来",
    "dust": "尘", "disquiet": "骚动", "on": "在",
    "circles": "圆环", "waking": "苏醒", "season": "时节",
    "age": "纪元", "fifth": "第五个", "violent": "暴力",
    "bright": "光明", "far": "远离", "refuge": "庇护所",
    "ghost": "幽灵", "tapes": "磁带", "god": "上帝",
    "astronaut": "宇航员", "helios": "赫利俄斯", "erebus": "厄瑞玻斯",
    "origins": "起源", "somnia": "梦", "beginning": "开端",
    "end": "终结", "embers": "余烬", "epitaph": "碑文",
    "all": "所有", "lights": "灯火", "hairy": "多毛",
    "amp": "音箱", "drooling": "流口水", "asunder": "分裂",
    "sweet": "甜蜜", "other": "其余", "distress": "苦痛",
    "lift": "举起", "your": "你的", "skinny": "纤瘦",
    "fists": "拳头", "like": "如同", "antennas": "天线",
    "heaven": "天堂", "yanqui": "美国佬",
    "american": "美国", "primeval": "洪荒", "big": "大",
    "bend": "弯", "how": "多么", "strange": "奇异",
    "innocence": "天真", "take": "照顾", "care": "好",
    "wilderness": "旷野", "rescue": "营救", "lone": "孤独的",
    "survivor": "幸存者", "prince": "阿瓦兰奇王子",
    "avalanche": "雪崩", "manglehorn": "曼格尔霍恩",
    "mosquito": "蚊子", "bowl": "碗", "those": "说",
    "earth": "地球", "cold": "寒冷", "dead": "死",
    "place": "地方", "come": "来", "die": "死", "young": "年轻",
    "every": "每个", "country": "国家", "happy": "快乐",
    "hardcore": "硬核", "never": "永远", "but": "但",
    "hawk": "鹰", "howling": "嚎", "bad": "坏", "fire": "火",
    "rock": "摇滚", "action": "行动", "rave": "狂欢",
    "tapes": "磁带", "beast": "野兽", "young": "年轻",
    "team": "小队", "revenants": "归来者",
    "another": "另一种", "language": "语言", "tunnel": "隧道",
    "blanket": "毛毯", "vespertine": "晚祷", "others": "他人",
    "part": "部", "one": "一", "two": "二", "young": "年轻",
    "mountain": "山", "new": "新", "millions": "千百万",
    "now": "现在", "living": "活着", "never": "不会",
    "die": "死", "standards": "标准", "home": "回家",
    "alone": "独自", "animals": "动物", "cowards": "懦夫",
    "spiderland": "蜘蛛之地", "stratosphere": "平流层",
    "nevermind": "别介意", "meteora": "流星圣殿", "grace": "恩典",
    "meddle": "干预", "folk": "民谣", "singer": "歌手",
    "interstellar": "星际穿越", "arrival": "降临",
    "underwater": "水下", "dangerous": "危险", "world": "世界",
    "miracle": "奇迹", "transfer": "转移", "dubbing": "配音",
    "xposed": "曝光", "hello": "你好", "south": "南", "lake": "湖",
    "silver": "银色", "daydream": "白日梦", "start": "从这里",
    "here": "开始", "enchantment": "魅力", "hush": "安静",
    "anything": "什么", "goes": "都可以", "japanese": "日本",
    "melodies": "旋律", "soul": "灵魂", "tango": "探戈",
    "joy": "喜悦", "peace": "安宁", "seven": "七", "years": "年",
    "tibet": "西藏", "memoirs": "回忆录", "geisha": "艺伎",
    "legend": "传奇", "appalachia": "阿巴拉契亚", "appalachian": "阿巴拉契亚",
    "waltz": "圆舞", "journey": "旅程", "brazil": "巴西",
    "obrigado": "谢谢", "goat": "山羊", "rodeo": "牛仔",
    "sessions": "集会", "silk": "丝绸", "road": "之路",
    "strangers": "陌生人", "meet": "相逢", "when": "当",
    "songs": "歌", "secret": "秘密", "garden": "花园",
    "white": "白色", "stones": "石头", "winter": "冬天",
    "poem": "诗篇", "once": "一次", "red": "红色", "moon": "月亮",
    "storyteller": "讲述者", "earthsongs": "地球之歌",
    "dawn": "黎明", "century": "世纪", "inside": "在里面",
    "singing": "唱歌", "just": "只有", "two": "两人",
    "sacred": "神圣", "night": "之夜", "christmas": "圣诞",
    "circle": "圆圈", "time": "时间", "nocturne": "夜曲",
    "collection": "典藏", "raise": "鼓舞", "you": "你",
    "orchestral": "管弦乐", "quiet": "安静", "loud": "喧闹",
    "riot": "暴动", "empty": "空荡", "street": "街道",
    "universe": "宇宙", "smiles": "微笑", "upon": "面对",
    "highway": "公路", "rider": "骑士", "dive": "潜入",
    "folk": "民间", "crime": "世纪", "laughing": "笑",
    "stock": "柄", "spirit": "灵", "eden": "伊甸",
    "fountain": "源泉", "piano": "钢琴", "stories": "故事",
    "wind": "风", "life": "生命", "grand": "侠盗",
    "theft": "猎车", "auto": "手", "bohemian": "波西米亚",
    "rhapsody": "狂想曲", "harry": "哈利", "potter": "波特",
    "deathly": "死亡", "hallows": "圣器", "la": "拉",
    "viva": "万岁", "vida": "生命", "death": "死亡",
    "friends": "朋友", "his": "他的", "nevermind": "别在意",
    "rabbit": "兔子", "hunts": "捕猎", "tigers": "老虎",
    "immeasurable": "无量", "intoxicatingly": "醉人地",
    "lost": "迷失", "music": "音乐", "stopped": "停下",
    "won't": "不会", "nothing": "没有", "beats": "比得上",
    "heart": "心", "stranger": "陌生人", "skin": "皮肤",
    "introducing": "认识", "hanggai": "杭盖", "another": "另一个",
    "heaven": "天堂", "ling": "另", "yi": "一", "ge": "个",
    "tian": "天", "tang": "堂", "rang": "让", "shui": "水",
    "dao": "倒", "liu": "流", "da": "大", "zhang": "丈", "fu": "夫",
    "ti": "替", "shen": "身", "yu": "雨", "chih": "一", "hsia": "直下",
    "sweetest": "最甜", "man": "男人", "reluctant": "不愿",
    "lonely": "寂寞", "long": "长", "story": "故事",
    "miracle": "奇迹", "coming": "归", "home": "来",
    "mix": "胡思", "match": "乱想", "dangerous": "危险",
    "world": "世界", "underwater": "水底", "xposed": "曝光",
    "silver": "银", "daydream": "日梦", "south": "南", "lake": "湖",
    "hello": "你好", "transfer": "转移", "loving": "爱",
    "dubbing": "配音", "start": "出发", "here": "这里",
    "yes": "是的", "shelter": "庇护所", "suffering": "苦难",
    "versus": "对决", "oscillate": "振荡", "key": "钥匙",
    "ikarous": "伊卡洛斯", "ikaros": "伊卡洛斯",
    "in": "在", "never": "从不", "out": "外",
    "off": "偏离", "beaten": "人迹", "path": "小路",
    "live": "现场", "dunk": "邓克", "fest": "音乐节",
    "made": "做成", "breath": "呼吸", "only": "而已",
    "love": "爱", "cartography": "地图学",
    "single": "一朵", "flower": "花", "triumph": "凯旋",
    "disaster": "灾祸", "away": "离开", "assassins": "暗杀",
    "pinocchio": "匹诺曹", "classical": "古典", "works": "重作",
    "berlin": "柏林", "usa": "美国", "ussr": "苏联",
    "sea": "海", "attila": "阿提拉", "notes": "笔记",
    "future": "未来", "our": "我们", "common": "共同",
    "nature": "自然", "new": "新", "impossibilities": "不可能",
    "not": "并非", "first": "第一次", "japanese": "日本",
    "melodies": "旋律", "hush": "嘘", "enchantment": "迷魅",
    "anything": "一切", "goes": "皆可", "appalachia": "阿帕拉契",
    "appalachian": "阿帕拉契", "soul": "魂", "tango": "探戈",
    "songs": "歌", "joy": "喜", "peace": "和平",
    "seven": "七年", "years": "在", "tibet": "西藏",
    "memoirs": "回忆", "geisha": "艺伎", "stock": "斯托克",
    "lulie": "露莉", "iceberg": "冰山", "plays": "演奏",
    "john": "约翰", "williams": "威廉姆斯", "ennio": "埃尼奥",
    "morricone": "莫里康内", "friends": "朋友们",
    "sing": "歌唱", "me": "我", "home": "回家",
    "when": "当", "strangers": "异乡人", "meet": "相遇",
    "silk": "丝路", "journeys": "行旅", "beyond": "彼岸",
    "horizon": "地平线", "simply": "纯粹", "baroque": "巴洛克",
    "solo": "独奏", "essential": "精选", "classic": "古典",
    "classics": "古典", "portrait": "肖像", "inspired": "灵感",
    "bach": "巴赫", "cello": "大提琴", "suites": "组曲",
    "great": "伟大", "concertos": "协奏曲",
}


def _gloss_album(title):
    """Translate an English album title when most content words are known."""
    raw = (title or "").strip()
    if not raw or re.search(r"[\u4e00-\u9fff]", raw):
        return raw
    cleaned = re.sub(r"[()\[\]{}:：,，.。!！?？/&+\-–—]+", " ", raw)
    cleaned = cleaned.replace("'", "'")
    words = [w for w in _key(cleaned).split(" ") if w]
    if not words:
        return raw
    content = [w for w in words if w not in _STOP and not w.isdigit()]
    if not content:
        return raw
    known = 0
    parts = []
    for word in words:
        if word in _STOP or word.isdigit():
            if word.isdigit():
                parts.append(word)
            continue
        zh = _WORDS.get(word)
        if zh:
            known += 1
            if zh:
                parts.append(zh)
        else:
            parts.append(word)
    if len(content) > 2 or known != len(content):
        return raw
    cjk_parts = [p for p in parts if re.search(r"[\u4e00-\u9fff]", p)]
    if any(len(p) < 2 for p in cjk_parts):
        return raw
    shown = "".join(parts).strip()
    return shown or raw


def display_album(album, artist=""):
    title = (album or "").strip()
    if not title:
        return title
    artist_key = _key(artist)
    album_key = _key(title)
    exact = _ALBUMS.get((artist_key, album_key)) or _BY_TITLE.get(album_key)
    if exact:
        return _with_original(exact, title)
    return _with_original(_gloss_album(title), title)


def _with_original(zh, original):
    """Show Chinese first, then the stored title, when the two differ."""
    zh = (zh or "").strip()
    original = (original or "").strip()
    if not zh:
        return original
    if not original or zh == original or original in zh:
        return zh
    if re.search(r"[\u4e00-\u9fff]", original) and not re.search(r"[A-Za-z]", original):
        return original
    return f"{zh}-{original}"


_BY_TITLE = {
    "resistance & the blessing": "抵抗与祝福",
    "raising your voice... trying to stop an echo": "抬高声音，试着止住回声",
    "chasing after shadows... living with the ghosts": "追逐影子，与鬼魂生活",
    "everything and nothing": "万物与虚无",
    "departure songs": "离别之歌",
    "big bend (an original soundtrack for public television)": "大弯",
    "the mosquito bowl (soundtrack from the netflix film)": "蚊子碗",
    "come on die young": "来吧，趁年轻死去",
    "les revenants": "亡者归来",
    "sixty horses in my herd": "我的马群有六十匹",
    "the sea and the bells": "海与钟",
    "china gate": "中国之门",
    "music for egon schiele": "席勒的音乐",
    "for long tomorrow": "为了漫长的明天",
    "love in the void": "虚空中的爱",
    "wind takes flight": "风起",
    "immeasurable light": "无量光",
    "all is wild, all is silent": "一切皆野，一切皆静",
    "all is wild, all is silent remixes": "一切皆野，一切皆静（混音）",
    "as the love continues": "爱仍在继续",
    "every country's sun": "各国的太阳",
    "finally we are no one": "终于我们谁也不是",
    "hardcore will never die, but you will": "硬核不死，但你会",
    "maybe they will sing for us tomorrow": "也许明天他们会为我们唱",
    "mr. beast": "野兽先生",
    "pebbles vol. 1, thailand pt. 1, originals artifacts from the psychedelic era": "卵石 第一卷：泰国迷幻时代",
    "pebbles vol. 2, thailand pt. 2, originals artifacts from the psychedelic era": "卵石 第二卷：泰国迷幻时代",
    "rivers arms": "河臂",
    "those who tell the truth shall die, those who tell the truth shall live forever": "说真话的人必死，说真话的人永生",
    "all of a sudden i miss everyone": "忽然我想念每一个人",
    "all of a sudden i miss everyone (remixes)": "忽然我想念每一个人（混音）",
    "the earth is not a cold dead place": "地球不是冰冷的死地",
    "take care, take care, take care": "保重，保重，保重",
    "how strange, innocence (anniversary edition)": "多么奇怪，纯真",
    "the wilderness": "荒野",
    "the rescue (anniversary edition)": "营救",
    "lift your skinny fists like antennas to heaven": "把瘦拳头像天线一样举向天空",
    "quiet is the new loud": "安静是新的喧哗",
    "riot on an empty street": "空街骚动",
    "con todo el mundo": "与全世界",
    "the universe smiles upon you": "宇宙对你微笑",
    "young team": "年轻小队",
    "happy songs for happy people": "给快乐的人的快乐歌",
    "the hawk is howling": "鹰在嚎",
    "the bad fire": "恶火",
    "rock action": "摇滚行动",
    "rave tapes": "狂欢磁带",
    "spiderland": "蜘蛛地",
    "spirit of eden (remastered hi-res version)": "伊甸园之灵",
    "laughing stock": "笑料",
    "folk singer": "民谣歌手",
    "nevermind": "从不介意",
    "meteora": "流星圣殿",
    "viva la vida or death and all his friends": "生命万岁",
    "crime of the century (192khz / remastered)": "世纪罪行",
    "the fountain ost": "珍爱源泉",
    "piano stories ii -the wind of life-": "钢琴故事Ⅱ：生命之风",
    "grand theft auto vi: the album": "侠盗猎车手VI",
    "you raise me up (the orchestral music of secret garden)": "你鼓舞了我",
    "songs of joy & peace": "欢乐与和平之歌",
    "soul of the tango": "探戈之魂",
    "the goat rodeo sessions": "山羊骑术聚会",
    "not our first goat rodeo": "并非第一次山羊骑术",
    "appalachia waltz": "阿巴拉契亚华尔兹",
    "appalachian journey": "阿巴拉契亚之旅",
    "obrigado brazil": "谢谢，巴西",
    "silk road journeys - when strangers meet": "丝路之旅：陌生人相遇",
    "anything goes": "随心所欲",
    "japanese melodies": "日本旋律",
    "yo-yo ma plays the music of john williams": "马友友演奏约翰·威廉姆斯",
    "yo-yo ma plays the music of john williams ((remastered))": "马友友演奏约翰·威廉姆斯",
    "yo-yo ma plays ennio morricone": "马友友演奏莫里康内",
    "hush (remastered)": "嘘",
    "memoirs of a geisha": "艺伎回忆录",
    "seven years in tibet": "西藏七年",
    "bohemian rhapsody": "波西米亚狂想曲",
    "interstellar (original motion picture soundtrack)": "星际穿越",
    "arrival": "降临",
    "la la land (original motion picture score)": "爱乐之城",
    "la la land (original motion picture soundtrack)": "爱乐之城",
    "harry potter and the deathly hallows, pt. 2 (original motion picture soundtrack)": "哈利·波特与死亡圣器（下）",
    "the legend of 1900 (original motion picture soundtrack)": "海上钢琴师",
    "lone survivor (original motion picture soundtrack)": "孤独幸存者",
    "reply 1988 director's cut (original television soundtrack)": "请回答1988 导演剪辑版",
    "le fabuleux destin d'amélie poulain (bande originale du film)": "天使艾米莉",
    "takk...": "谢谢…",
    "takk... (20th anniversary remaster)": "谢谢…",
    "ágætis byrjun": "良好的开端",
    "átta": "八",
    "start from here": "从这里开始",
    "mix & match": "胡思乱想",
    "di-dar": "菲靡靡之音",
    "coming home": "归来",
    "transfer": "转移",
    "underwater": "水底",
    "dangerous world": "危险世界",
    "xposed": "曝光",
    "stranger under my skin": "皮下的陌生人",
    "nothing beats like a heart": "没有什么比得上一颗心",
    "silver daydream": "银色白日梦",
    "south lake": "南湖",
    "intoxicatingly lost": "迷醉",
    "the sweetest man": "男人的好",
    "da zhang fu": "大丈夫",
    "it's a long story": "一言难尽",
    "miracle": "奇迹",
    "reluctant to be lonely": "不甘寂寞",
    "ti shen": "替身",
    "yu i chih hsia": "雨一直下",
    "rang shui dao liu": "让水倒流",
    "ling yi ge tian tang": "另一个天堂",
    "7 objects in another infinite space": "另一个无限空间里的七个物件",
    "the music won't be stopped": "不要停止我的音乐",
    "introducing hanggai": "杭盖",
    "songs from a secret garden": "神秘园",
    "white stones": "白石",
    "earthsongs": "地球之歌",
    "winter poem": "冬日诗篇",
    "once in a red moon": "一轮红月",
    "storyteller": "说书人",
    "nocturne: the 25th anniversary collection": "夜曲：二十五周年",
    "dawn of a new century": "新世纪的黎明",
    "inside i'm singing": "我在心里歌唱",
    "just the two of us": "只有我们两个",
    "sacred night - the christmas album": "神圣之夜",
    "songs in the circle of time": "时间之环",
    "grace": "恩典",
    "meddle": "迷航",
    "highway rider": "公路骑士",
    "dive": "下潜",
    "animals": "动物",
    "stratosphere": "平流层",
    "kenotic": "虚己",
    "zenith": "天顶",
    "enchantment": "魅惑",
}


_CREDIT_SEP = re.compile(r"\s*(?:~|;|；|、|\s/\s)\s*")


def display_credit(credit):
    text = (credit or "").strip()
    if not text:
        return text
    parts = [p.strip() for p in _CREDIT_SEP.split(text) if p.strip()]
    if len(parts) <= 1:
        return display_artist(text)
    shown = [display_artist(part) for part in parts]
    if shown == parts:
        return text
    return " / ".join(shown)


def search_aliases(title, artist, album, album_artist):
    """Extra Chinese text so a Chinese query still hits the original tags."""
    bits = []
    for raw, shown in (
        (artist, display_credit(artist)),
        (album_artist, display_credit(album_artist)),
        (album, display_album(album, album_artist or artist)),
    ):
        if shown and shown != (raw or "").strip():
            bits.append(shown)
    if title:
        shown_title = display_album(title, album_artist or artist)
        if shown_title != title.strip():
            bits.append(shown_title)
    return " ".join(bits)
