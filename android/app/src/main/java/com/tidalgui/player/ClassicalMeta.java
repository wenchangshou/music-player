package com.tidalgui.player;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classical music metadata intelligence (Roon / Apple Music Classical style):
 * <ul>
 *   <li>Detects classical tracks from tags, catalogue numbers, composers, ensembles and forms;</li>
 *   <li>Extracts {@code WORK} and {@code PART} (movement) from embedded tags or untagged track titles;</li>
 *   <li>Normalizes bilingual composer names (e.g. "Ludwig van Beethoven" / "贝多芬") and catalogue keys
 *       (e.g. {@code Op. 67}, {@code BWV 1007}, {@code K. 466}) so recordings across albums merge into one Work;</li>
 *   <li>Separates Conductors, Ensembles (Orchestras / Quartets / Choirs) and Soloists;</li>
 *   <li>Groups album tracks by Disc + Work and shuffles by complete Work rather than loose movements.</li>
 * </ul>
 */
final class ClassicalMeta {
    private ClassicalMeta() {}

    /** Canonical bilingual composer table: key -> {Chinese, Western, alias patterns...}. */
    private static final String[][] COMPOSER_TABLE = {
            {"cpe_bach", "C.P.E. 巴赫 · C.P.E. Bach", "Carl Philipp Emanuel Bach", "C.P.E. Bach", "C. P. E. Bach"},
            {"bach", "巴赫 · J.S. Bach", "Johann Sebastian Bach", "J.S. Bach", "J. S. Bach", "JS Bach", "Bach", "巴赫"},
            {"handel", "亨德尔 · G.F. Handel", "George Frideric Handel", "Georg Friedrich Händel", "Georg Friedrich Handel", "G.F. Handel", "Handel", "Händel", "亨德尔", "韩德尔"},
            {"vivaldi", "维瓦尔第 · Antonio Vivaldi", "Antonio Vivaldi", "Vivaldi", "维瓦尔第", "韦瓦第"},
            {"scarlatti", "斯卡拉蒂 · Domenico Scarlatti", "Domenico Scarlatti", "D. Scarlatti", "斯卡拉蒂"},
            {"telemann", "泰勒曼 · G.P. Telemann", "Georg Philipp Telemann", "Telemann", "泰勒曼"},
            {"purcell", "珀塞尔 · Henry Purcell", "Henry Purcell", "Purcell", "珀塞尔", "普赛尔"},
            {"monteverdi", "蒙特威尔第 · Claudio Monteverdi", "Claudio Monteverdi", "Monteverdi", "蒙特威尔第"},
            {"corelli", "科雷利 · Arcangelo Corelli", "Arcangelo Corelli", "Corelli", "科雷利"},
            {"pachelbel", "帕赫贝尔 · Johann Pachelbel", "Johann Pachelbel", "Pachelbel", "帕赫贝尔"},
            {"haydn", "海顿 · Joseph Haydn", "Franz Joseph Haydn", "Joseph Haydn", "J. Haydn", "Haydn", "海顿"},
            {"mozart", "莫扎特 · W.A. Mozart", "Wolfgang Amadeus Mozart", "W.A. Mozart", "W. A. Mozart", "Mozart", "莫扎特", "莫札特"},
            {"beethoven", "贝多芬 · L. v. Beethoven", "Ludwig van Beethoven", "L. van Beethoven", "L. v. Beethoven", "L.v. Beethoven", "Beethoven", "贝多芬"},
            {"schubert", "舒伯特 · Franz Schubert", "Franz Schubert", "F. Schubert", "Schubert", "舒伯特"},
            {"schumann", "舒曼 · Robert Schumann", "Robert Schumann", "R. Schumann", "Schumann", "舒曼"},
            {"clara_schumann", "克拉拉·舒曼 · Clara Schumann", "Clara Schumann", "克拉拉·舒曼"},
            {"mendelssohn", "门德尔松 · Felix Mendelssohn", "Felix Mendelssohn", "Felix Mendelssohn Bartholdy", "Mendelssohn", "门德尔松", "孟德尔颂"},
            {"chopin", "肖邦 · Frédéric Chopin", "Frédéric Chopin", "Frederic Chopin", "F. Chopin", "Chopin", "肖邦", "萧邦"},
            {"liszt", "李斯特 · Franz Liszt", "Franz Liszt", "F. Liszt", "Liszt", "李斯特"},
            {"brahms", "勃拉姆斯 · Johannes Brahms", "Johannes Brahms", "J. Brahms", "Brahms", "勃拉姆斯", "布拉姆斯"},
            {"tartini", "塔尔蒂尼 · Giuseppe Tartini", "Giuseppe Tartini", "塔尔蒂尼"},
            {"paganini", "帕格尼尼 · Niccolò Paganini", "Niccolò Paganini", "Niccolo Paganini", "Paganini", "帕格尼尼"},
            {"berlioz", "柏辽兹 · Hector Berlioz", "Hector Berlioz", "Berlioz", "柏辽兹", "白辽士"},
            {"wagner", "瓦格纳 · Richard Wagner", "Richard Wagner", "R. Wagner", "Wagner", "瓦格纳", "华格纳"},
            {"verdi", "威尔第 · Giuseppe Verdi", "Giuseppe Verdi", "Verdi", "威尔第"},
            {"puccini", "普契尼 · Giacomo Puccini", "Giacomo Puccini", "Puccini", "普契尼"},
            {"rossini", "罗西尼 · Gioachino Rossini", "Gioachino Rossini", "Rossini", "罗西尼"},
            {"bizet", "比才 · Georges Bizet", "Georges Bizet", "Bizet", "比才"},
            {"bruckner", "布鲁克纳 · Anton Bruckner", "Anton Bruckner", "Bruckner", "布鲁克纳"},
            {"mahler", "马勒 · Gustav Mahler", "Gustav Mahler", "G. Mahler", "Mahler", "马勒"},
            {"strauss_r", "理查·施特劳斯 · Richard Strauss", "Richard Strauss", "R. Strauss", "理查·施特劳斯", "理查施特劳斯"},
            {"strauss_j", "小约翰·施特劳斯 · Johann Strauss II", "Johann Strauss II", "Johann Strauss Jr.", "Johann Strauß II", "小约翰·施特劳斯"},
            {"tchaikovsky", "柴可夫斯基 · P.I. Tchaikovsky", "Pyotr Ilyich Tchaikovsky", "Peter Ilyich Tchaikovsky", "P.I. Tchaikovsky", "P. I. Tchaikovsky", "Tchaikovsky", "Tschaikowsky", "Tchaïkovski", "Tchaikovski", "柴可夫斯基", "柴科夫斯基"},
            {"rachmaninoff", "拉赫玛尼诺夫 · Sergei Rachmaninoff", "Sergei Rachmaninoff", "Sergei Rachmaninov", "S. Rachmaninoff", "Rachmaninoff", "Rachmaninov", "拉赫玛尼诺夫", "拉赫曼尼诺夫"},
            {"mussorgsky", "穆索尔斯基 · Modest Mussorgsky", "Modest Mussorgsky", "Mussorgsky", "穆索尔斯基"},
            {"rimsky", "里姆斯基-科萨科夫 · N. Rimsky-Korsakov", "Nikolai Rimsky-Korsakov", "Rimsky-Korsakov", "里姆斯基-科萨科夫"},
            {"scriabin", "斯克里亚宾 · Alexander Scriabin", "Alexander Scriabin", "Scriabin", "斯克里亚宾"},
            {"prokofiev", "普罗科菲耶夫 · Sergei Prokofiev", "Sergei Prokofiev", "Prokofiev", "普罗科菲耶夫", "普罗高菲夫"},
            {"shostakovich", "肖斯塔科维奇 · Dmitri Shostakovich", "Dmitri Shostakovich", "D. Shostakovich", "Shostakovich", "Shostakovitch", "肖斯塔科维奇", "萧斯塔高维契"},
            {"tormis", "托尔米斯 · Veljo Tormis", "Veljo Tormis", "V. Tormis", "Tormis", "托尔米斯", "托爾米斯", "托米斯"},
            {"stravinsky", "斯特拉文斯基 · Igor Stravinsky", "Igor Stravinsky", "Stravinsky", "斯特拉文斯基", "史特拉汶斯基"},
            {"dvorak", "德沃夏克 · Antonín Dvořák", "Antonín Dvořák", "Antonin Dvorak", "Dvořák", "Dvorák", "Dvořak", "Dvorak", "德沃夏克", "德弗札克"},
            {"field", "约翰·菲尔德 · John Field", "John Field", "Field, John", "约翰·菲尔德", "约翰菲尔德", "約翰·菲爾德"},
            {"bruch", "马克斯·布鲁赫 · Max Bruch", "Max Bruch", "Bruch, Max", "马克斯·布鲁赫", "马克斯布鲁赫", "馬克斯·布魯赫"},
            {"smetana", "斯美塔那 · Bedřich Smetana", "Bedřich Smetana", "Bedrich Smetana", "Smetana", "斯美塔那"},
            {"janacek", "雅纳切克 · Leoš Janáček", "Leoš Janáček", "Leos Janacek", "Janáček", "Janacek", "雅纳切克"},
            {"bartok", "巴托克 · Béla Bartók", "Béla Bartók", "Bela Bartok", "Bartók", "Bartok", "巴托克"},
            {"grieg", "格里格 · Edvard Grieg", "Edvard Grieg", "Grieg", "格里格", "葛利格"},
            {"sibelius", "西贝柳斯 · Jean Sibelius", "Jean Sibelius", "Sibelius", "西贝柳斯"},
            {"einaudi", "埃伊纳乌迪 · Ludovico Einaudi", "Ludovico Einaudi", "Einaudi", "埃伊纳乌迪"},
            {"elgar", "埃尔加 · Edward Elgar", "Edward Elgar", "Sir Edward Elgar", "Elgar", "埃尔加", "艾尔加"},
            {"holst", "霍尔斯特 · Gustav Holst", "Gustav Holst", "Holst", "霍尔斯特"},
            {"vaughan_williams", "沃恩·威廉斯 · R. Vaughan Williams", "Ralph Vaughan Williams", "Vaughan Williams", "沃恩·威廉斯"},
            {"britten", "布里顿 · Benjamin Britten", "Benjamin Britten", "Britten", "布里顿"},
            {"debussy", "德彪西 · Claude Debussy", "Claude Debussy", "C. Debussy", "Debussy", "德彪西"},
            {"ravel", "拉威尔 · Maurice Ravel", "Maurice Ravel", "M. Ravel", "Ravel", "拉威尔"},
            {"faure", "福雷 · Gabriel Fauré", "Gabriel Fauré", "Gabriel Faure", "Fauré", "Faure", "福雷", "佛瑞"},
            {"satie", "萨蒂 · Erik Satie", "Erik Satie", "Satie", "萨蒂"},
            {"saint_saens", "圣-桑 · Camille Saint-Saëns", "Camille Saint-Saëns", "Camille Saint-Saens", "Saint-Saëns", "Saint-Saens", "圣-桑", "圣桑"},
            {"franck", "弗兰克 · César Franck", "César Franck", "Cesar Franck", "弗兰克"},
            {"messiaen", "梅西安 · Olivier Messiaen", "Olivier Messiaen", "Messiaen", "梅西安"},
            {"part", "阿沃·帕特 · Arvo Pärt", "Arvo Pärt", "Arvo Part", "阿沃·帕特"},
            {"he_zhanhao", "何占豪 / 陈钢", "何占豪", "He Zhanhao"}
    };

    private static final Pattern REHEARSAL = Pattern.compile(
            "(?i)[（(\\[][^()（）\\[\\]]*(?:\\brehearsals?\\b|排练|排練)[^()（）\\[\\]]*[）)\\]]");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Map<String, String[]> ALIAS_LOOKUP = new HashMap<>();
    /** Pre-folded (alias, key, display, canonical) tuples built once at class load — zero allocations per track. */
    private static final List<String[]> SUBSTRING_ALIASES = new ArrayList<>();
    static {
        for (String[] row : COMPOSER_TABLE) {
            String key = row[0];
            String display = row[1];
            String[] info = new String[]{key, display, row[2]};
            for (int i = 2; i < row.length; i++) {
                String f = fold(row[i]);
                ALIAS_LOOKUP.put(f, info);
                if (f.length() >= 4 || (f.length() >= 2 && f.codePointAt(0) >= 0x4e00)) {
                    SUBSTRING_ALIASES.add(new String[]{f, key, display, row[2]});
                }
            }
            ALIAS_LOOKUP.put(fold(display), info);
        }
    }

    private static final Pattern CHOIR_PATTERN = Pattern.compile("(?i)Choir|Chorus|\\bChor\\b|\\bChorale\\b|Singverein|合唱团");
    private static final Pattern ENSEMBLE_PATTERN = Pattern.compile(
            "Orchestr|Philharmoni|Symphon|Sinfoni|Quartet|Quartett|Quintet|Trio|Ensemble|Chamber|Choir|"
                    + "\\bBay Brass\\b|Consort|Kammer|Staatskapelle|Gewandhaus|Academy of| Cappella|Solisten|"
                    + "交响乐团|爱乐|管弦乐团|室内乐团|民族乐团|四重奏|五重奏|三重奏|合唱团|合奏团|古乐团",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CONDUCTOR_HINT = Pattern.compile(
            "(?i)\\b(conductor|dir\\.|dirigent|cond\\.)\\b|指挥");

    /** Known legendary conductors so credit strings without explicit tags still classify cleanly. */
    private static final Pattern KNOWN_CONDUCTORS = Pattern.compile(
            "\\b(Karajan|Abbado|Bernstein|Kleiber|Furtw[äa]ngler|Celibidache|B[öo]hm|Solti|Haitink|Jansons|"
                    + "Rattle|Dudamel|Nelsons|Chailly|Muti|Barenboim|Ozawa|Szell|Walter|Klemperer|Toscanini|"
                    + "Mravinsky|Kondrashin|Svetlanov|Gergiev|Currentzis|Harnoncourt|Gardiner|Herreweghe|"
                    + "Koopman|Savall|Boulez|Wand|Blomstedt|Thielemann|M[äa]kel[äa]|Petrenko|Salonen|Hans Graf|Michael Tilson Thomas)\\b"
                    + "|汉斯·格拉夫"
                    + "|卡拉扬|阿巴多|伯恩斯坦|克莱伯|富特文格勒|切利比达克|伯姆|索尔蒂|海廷克|杨松斯|拉特尔|杜达梅尔|"
                    + "穆蒂|巴伦博伊姆|小泽征尔|塞尔|瓦尔特|克伦佩勒|托斯卡尼尼|久石让|余隆|吕嘉",
            Pattern.CASE_INSENSITIVE);

    /** Catalogue identifier for canonical work matching across different recordings. */
    private static final Pattern CATALOGUE_CODE = Pattern.compile(
            "(?i)\\b(Op\\.?\\s*\\d+[a-z]?(?:\\s*,?\\s*No\\.?\\s*\\d+)?|"
                    + "BWV\\s*\\d+[a-z]?|"
                    + "KV?\\.?\\s*\\d+[a-z]?|"
                    + "Hob\\.?\\s*[IVX]+\\s*[:.]?\\s*\\d+[a-z]?|"
                    + "RV\\s*\\d+[a-z]?|"
                    + "D\\.?\\s*\\d{2,4}[a-z]?|"
                    + "S\\.?\\s*\\d{2,4}[a-z]?|"
                    + "HWV\\s*\\d+[a-z]?|"
                    + "WoO\\s*\\d+[a-z]?|"
                    + "Sz\\.?\\s*\\d+|"
                    + "BB\\s*\\d+)");

    /**
     * Splits "Work Title: I. Movement" or "Work Title - 1. Movement" or "Work Title - Allegro".
     * Group 1 = work, Group 2 = movement.
     */
    private static final Pattern COLON_MOVEMENT = Pattern.compile(
            "^(.{4,}?)\\s*[:：]\\s*((?:[IVXLCDM]{1,6}\\s*[.、:：\\-\\s]|\\d{1,2}\\s*[.、:：\\-)）\\s]|"
                    + "第[一二三四五六七八九十百\\d]+[乐章幕场曲首变奏]|"
                    + "(?:No\\.?\\s*\\d+|Var(?:iation)?\\.?\\s*\\d+|Act\\s+[IVX\\d]+|Scene\\s+[IVX\\d]+)|"
                    + "(?:Allegro|Adagio|Andante|Andantino|Largo|Larghetto|Presto|Prestissimo|Moderato|Vivace|"
                    + "Grave|Lento|Menuetto|Minuet|Scherzo|Rondo|Finale|Overture|Ouvert[üu]re|Prelud|Pr[ée]lud|"
                    + "Aria|Gavotte|Sarabande|Gigue|Allemande|Courante|Bourr[ée]e|Chaconne|Passacaglia|Fuga|Fugue|"
                    + "Kyrie|Gloria|Credo|Sanctus|Benedictus|Agnus Dei|Dies irae|Lacrimosa|Introitus)).*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern DASH_MOVEMENT = Pattern.compile(
            "^(.{5,}?)\\s+(?:[-–—/])\\s+((?:[IVXLCDM]{1,6}\\s*[.、:：\\-\\s]|\\d{1,2}\\s*[.、:：\\-)）]|"
                    + "第[一二三四五六七八九十百\\d]+[乐章幕场曲首变奏]|"
                    + "(?:Allegro|Adagio|Andante|Andantino|Largo|Larghetto|Presto|Moderato|Vivace|"
                    + "Menuetto|Scherzo|Rondo|Finale)).*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern LEADING_TRACK_NUM = Pattern.compile("^\\d{1,2}\\s*[.\\-]\\s+(?=[A-Za-z\\u4e00-\\u9fff])");

    /**
     * A title that is only a movement label: "II. Largo", "1. Allegro con brio", "第3乐章".
     * Groups: 1 roman, 2 chinese/arabic 乐章 index, 3 No./Mov. index, 4 bare arabic index, 5 body.
     * Numbered groups only: named groups crash on API 23-25.
     */
    private static final Pattern MOVEMENT_HEAD = Pattern.compile(
            "^(?:([IVXLCDM]{1,6})\\s*[.、]\\s*"
                    + "|第\\s*([一二三四五六七八九十]{1,3}|\\d{1,2})\\s*乐章\\s*"
                    + "|(?:No\\.?|Mov(?:ement)?\\.?)\\s*(\\d{1,2})\\s*[.、:：\\-–—]?\\s*"
                    + "|(\\d{1,2})\\s*[.、]\\s*)(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TEMPO_START = Pattern.compile(
            "^(?:allegro|adagio|andante|andantino|largo|larghetto|presto|prestissimo|moderato|vivace|"
                    + "grave|lento|menuetto|minuet|menuet|menuets|minuets|scherzo|rondo|finale|overture|prelude|prélude|"
                    + "allemande|courante|corrente|sarabande|gigue|giga|gavotte|gavottes|aria|fugue|fuga|chaconne|passacaglia|"
                    + "pastorale|capriccio|maestoso|adagietto|bourree|bourrée|bourée|bouree|praeludium)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WORK_FORM = Pattern.compile(
            "(?i)\\b(symphony|concerto|sonata|quartet|quintet|suite|partita|mass|requiem|opera|oratorio|"
                    + "ou?verture\\s+(?:no|nr)\\.?\\s*\\d+|cantata|op\\.?\\s*\\d|bwv|hwv|\\brv\\b|k\\.?\\s*\\d+)\\b|交响|协奏|奏鸣|组曲|弥撒|安魂|歌剧");
    private static final Pattern GENERIC_DISC = Pattern.compile(
            "(?i)^(cd|disc|disk)\\s*\\d+$|^第?\\s*\\d+\\s*碟$");
    private static final Pattern INTERIOR_DANCE = Pattern.compile(
            "\\b(allemande|courante|corrente|sarabande|gigue|giga|menuet|minuet|bourr?ee|gavotte)\\b");
    private static final Pattern OPENING_MOVEMENT = Pattern.compile(
            "^(prelude|preludio|praeludium|ouverture|overture|intrada|sinfonia|toccata)\\b");
    private static final Map<String, Integer> ROMAN_INDEX = new HashMap<>();
    private static final Map<String, Integer> CN_INDEX = new HashMap<>();
    static {
        String[] romans = {"i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x",
                "xi", "xii", "xiii", "xiv", "xv", "xvi", "xvii", "xviii", "xix", "xx"};
        for (int i = 0; i < romans.length; i++) ROMAN_INDEX.put(romans[i], i + 1);
        String[] cns = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        for (int i = 0; i < cns.length; i++) CN_INDEX.put(cns[i], i + 1);
    }

    private static String fold(String value) {
        if (value == null || value.isEmpty()) return "";
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return "";
        return SPACES.matcher(trimmed).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    private static final Pattern CLASSICAL_PATH = Pattern.compile(
            "(?i)(?:^|/|%2f|:)(classical|music-classical|古典|古典音乐)(?:/|%2f|$)");
    private static final Pattern POPULAR_PATH = Pattern.compile(
            "(?i)(?:^|/|%2f|:)(popular|pop-music|流行|流行音乐|现代音乐)(?:/|%2f|$)");

    static boolean isClassicalPath(String pathOrUri) {
        return pathOrUri != null && !pathOrUri.isEmpty() && CLASSICAL_PATH.matcher(pathOrUri).find();
    }

    /** True when the track belongs in the Classical source rather than the Popular/Local source. */
    static boolean isClassical(TidalClient.Track track) {
        if (track == null) return false;
        JSONObject p = track.payload;
        if (p != null) {
            String pathHint = p.optString("local_uri") + " " + p.optString("local_root") + " " + p.optString("file_name");
            if (CLASSICAL_PATH.matcher(pathHint).find()) return true;
            if (POPULAR_PATH.matcher(pathHint).find()) return false;
            if (!p.optString("work").trim().isEmpty()
                    || !p.optString("conductor").trim().isEmpty()
                    || !p.optString("ensemble").trim().isEmpty()) {
                return true;
            }
            String composer = p.optString("composer").trim();
            if ((!composer.isEmpty() && taggedComposer(composer) != null) || verifiedAlbumComposer(track.album) != null) {
                // Guard against pop songs sampling classical composers when genre explicitly says Pop/Hip-Hop/Rock.
                String genre = p.optString("genre").toLowerCase(Locale.ROOT);
                if (!genre.contains("pop") && !genre.contains("hip-hop") && !genre.contains("rap") && !genre.contains("rock")) {
                    return true;
                }
            }
        }
        return ListeningGuide.isClassical(track);
    }

    private static String[] matchKnownComposer(String candidate) {
        return matchKnownComposer(candidate, false);
    }

    private static String[] matchKnownComposer(String candidate, boolean requireSingle) {
        if (candidate == null || candidate.trim().isEmpty()) return null;
        String f = fold(candidate);
        String[] exact = ALIAS_LOOKUP.get(f);
        if (exact != null) return exact;
        String lower = " " + f + " ";
        String[] match = null;
        for (int i = 0; i < SUBSTRING_ALIASES.size(); i++) {
            String[] entry = SUBSTRING_ALIASES.get(i);
            if (containsToken(lower, entry[0])) {
                if (match != null && !entry[1].equals(match[0])) return null;
                if (match == null) match = new String[]{entry[1], entry[2], entry[3]};
                if (!requireSingle) return match;
            }
        }
        return match;
    }

    // Keep this conductor out of the general artist-to-composer lookup.
    private static final String[] TILSON_THOMAS = {
            "tilson_thomas", "迈克尔·蒂尔森·托马斯 · Michael Tilson Thomas", "Michael Tilson Thomas"
    };

    private static String[] taggedComposer(String name) {
        if (name.equalsIgnoreCase("Michael Tilson Thomas") || name.equals("迈克尔·蒂尔森·托马斯")) return TILSON_THOMAS;
        return matchKnownComposer(name);
    }

    private static String[] verifiedAlbumComposer(String album) {
        switch (asciiFold(album).trim()) {
            case "grace: the music of michael tilson thomas": return TILSON_THOMAS;
            case "rubinstein collection, vol. 49: chopin: nocturnes": return ALIAS_LOOKUP.get("chopin");
            case "dvorak in prague: a celebration":
            case "dvorak in prague: a celebration (remastered)": return ALIAS_LOOKUP.get("dvorak");
            default: return null;
        }
    }

    private static final String LISZT_SCHUMANN = "Liszt: Sonata in B Minor, Schumann: Kreisleriana, Arabesque";
    private static final String RACHMANINOFF_PROKOFIEV = "Rachmaninoff & Prokofiev: Cello Sonatas";
    private static final Pattern RELEASE_NUMBER = Pattern.compile(
            "(?i)\\b(op(?:us)?|s)\\.?\\s*(\\d+[a-z]?)\\b(\\s*[-–—]\\s*\\d+)?");

    private static final Pattern ALBUM_PARTS = Pattern.compile("[&/;；|–—]|\\s-\\s");

    /** A number in "A: Work, Op. 1 & B: Work" is not a shared catalogue number. */
    private static boolean hasMultipleComposerPrefixes(String album) {
        album = album.replace('：', ':');
        if (album.indexOf(':') == album.lastIndexOf(':')) return false;
        String composer = null;
        for (String part : ALBUM_PARTS.split(album)) {
            int colon = part.indexOf(':');
            if (colon <= 0) continue;
            String[] known = matchKnownComposer(part.substring(0, colon), true);
            if (known == null) continue;
            if (composer != null && !composer.equals(known[0])) return true;
            composer = known[0];
        }
        return false;
    }

    private static boolean isMixedRelease(String album) {
        return LISZT_SCHUMANN.equalsIgnoreCase(album.trim()) || RACHMANINOFF_PROKOFIEV.equalsIgnoreCase(album.trim());
    }

    private static String[] mixedReleaseComposer(String album, String work, String title) {
        if (!isMixedRelease(album)) return null;
        String code = "";
        for (String text : new String[]{work, title}) {
            Matcher hit = RELEASE_NUMBER.matcher(text);
            while (hit.find()) {
                if (hit.group(3) != null) return null; // A range does not identify a single work.
                String current = ("s".equalsIgnoreCase(hit.group(1)) ? "s" : "op") + hit.group(2);
                if (!code.isEmpty() && !code.equals(current)) return null;
                code = current;
            }
        }
        if (LISZT_SCHUMANN.equalsIgnoreCase(album.trim())) {
            if (code.equals("s178")) return ALIAS_LOOKUP.get("liszt");
            if (code.equals("op16") || code.equals("op18")) return ALIAS_LOOKUP.get("schumann");
        } else {
            if (code.equals("op19")) return ALIAS_LOOKUP.get("rachmaninoff");
            if (code.equals("op119")) return ALIAS_LOOKUP.get("prokofiev");
        }
        return null;
    }

    private static boolean containsToken(String paddedLower, String token) {
        int idx = paddedLower.indexOf(token);
        while (idx >= 0) {
            char before = idx > 0 ? paddedLower.charAt(idx - 1) : ' ';
            int afterIdx = idx + token.length();
            char after = afterIdx < paddedLower.length() ? paddedLower.charAt(afterIdx) : ' ';
            boolean cjk = token.codePointAt(0) >= 0x4e00;
            if (cjk || (!Character.isLetterOrDigit(before) && !Character.isLetterOrDigit(after))) return true;
            idx = paddedLower.indexOf(token, idx + 1);
        }
        return false;
    }

    static final class ParsedWork {
        final String composerKey;
        final String composer;
        final String workKey;
        final String work;
        final String movement;
        final String conductor;
        final String ensemble;
        final List<String> soloists;
        final String performerLine;
        final String discSubtitle;
        final boolean multiMovementCandidate;
        /** 1-based movement index when the title itself is only a movement label; 0 if unnumbered. */
        final int movementIndex;
        /** Title carries no work name, only a movement label such as "II. Largo". */
        final boolean movementOnly;

        ParsedWork(String composerKey, String composer, String workKey, String work, String movement,
                   String conductor, String ensemble, String performerLine, String discSubtitle,
                   boolean multiMovementCandidate) {
            this(composerKey, composer, workKey, work, movement, conductor, ensemble, performerLine,
                    discSubtitle, multiMovementCandidate, 0, false, Collections.emptyList());
        }

        ParsedWork(String composerKey, String composer, String workKey, String work, String movement,
                   String conductor, String ensemble, String performerLine, String discSubtitle,
                   boolean multiMovementCandidate, int movementIndex, boolean movementOnly, List<String> soloists) {
            this.composerKey = composerKey;
            this.composer = composer;
            this.workKey = workKey;
            this.work = work;
            this.movement = movement;
            this.conductor = conductor;
            this.ensemble = ensemble;
            this.soloists = soloists;
            this.performerLine = performerLine;
            this.discSubtitle = discSubtitle;
            this.multiMovementCandidate = multiMovementCandidate;
            this.movementIndex = movementIndex;
            this.movementOnly = movementOnly;
        }

        ParsedWork rebound(String composerKey, String composer, String workKey, String work, boolean multiMovement) {
            return new ParsedWork(composerKey, composer, workKey, work, movement, conductor, ensemble,
                    performerLine, discSubtitle, multiMovement, movementIndex, false, soloists);
        }
    }

    /** Parses composer, work, movement and performer roles for a track. */
    static ParsedWork parse(TidalClient.Track track) {
        if (track == null) {
            return new ParsedWork("", "", "", "", "", "", "", "", "", false);
        }
        JSONObject p = track.payload == null ? new JSONObject() : track.payload;
        String rawTitle = UiKit.displayTitle(track).trim();
        rawTitle = LEADING_TRACK_NUM.matcher(rawTitle).replaceFirst("");

        String tagWork = p.optString("work").trim();
        String tagPart = p.optString("part").trim();
        String tagComposer = p.optString("composer").trim();
        String tagConductor = p.optString("conductor").trim();
        String tagEnsemble = p.optString("ensemble").trim();
        String discSubtitle = p.optString("disc_subtitle").trim();

        // 1. Extract leading "Composer: ..." prefix from title or tagWork if present
        String prefixComposer = "";
        String workingTitle = rawTitle;
        int colon = workingTitle.indexOf(':');
        if (colon < 0) colon = workingTitle.indexOf('：');
        if (colon > 1 && colon < 36) {
            String head = workingTitle.substring(0, colon).trim();
            if (matchKnownComposer(head) != null) {
                prefixComposer = head;
                workingTitle = workingTitle.substring(colon + 1).trim();
            }
        }
        if (!tagWork.isEmpty()) {
            int wColon = tagWork.indexOf(':');
            if (wColon < 0) wColon = tagWork.indexOf('：');
            if (wColon > 1 && wColon < 36) {
                String head = tagWork.substring(0, wColon).trim();
                if (matchKnownComposer(head) != null) {
                    if (prefixComposer.isEmpty()) prefixComposer = head;
                    tagWork = tagWork.substring(wColon + 1).trim();
                }
            }
        }

        // 2. Determine Composer
        String composerKey = "";
        String composer = "";
        if (!tagComposer.isEmpty() && !tagComposer.equalsIgnoreCase("unknown")
                && !tagComposer.equalsIgnoreCase("unknown composer") && !tagComposer.equals("未知作曲家")) {
            List<String> names = LocalLibrary.splitArtists(tagComposer);
            String firstComposer = names.isEmpty() ? tagComposer : names.get(0);
            String[] known = taggedComposer(firstComposer);
            composerKey = known == null ? fold(firstComposer) : known[0];
            composer = known == null ? firstComposer.trim() : known[1];
        } else {
            String[] known = matchKnownComposer(prefixComposer);
            if (known == null) known = verifiedAlbumComposer(track.album);
            if (known == null) known = mixedReleaseComposer(track.album, tagWork, rawTitle);
            if (known == null) known = matchKnownComposer(track.artist + " ; " + p.optString("album_artist"));
            if (known == null) known = matchKnownComposer(track.album, true);
            if (known != null) {
                composerKey = known[0];
                composer = known[1];
            }
        }

        // A WORK tag that is itself only "II. Largo" is a mis-tagged movement, not a work.
        if (movementHead(tagWork) != null && tagWork.length() < 48) tagWork = "";

        // 3. Determine Work & Movement
        String work = tagWork;
        String movement = tagPart;
        boolean multiMovement = !tagWork.isEmpty() && !tagPart.isEmpty();
        int movementIndex = 0;
        boolean movementOnly = false;

        if (work.isEmpty() && movementHead(workingTitle) == null) {
            Matcher cm = COLON_MOVEMENT.matcher(workingTitle);
            if (cm.matches()) {
                String left = cm.group(1).trim();
                String right = cm.group(2).trim();
                if (right.matches("(?i)no\\.?\\s*\\d+\\s+in\\b.*")) {
                    work = workingTitle;
                    movement = workingTitle;
                } else if (CATALOGUE_CODE.matcher(right).find() && !CATALOGUE_CODE.matcher(left).find()) {
                    work = right;
                    movement = right;
                } else {
                    work = left.replaceAll("(?i)(?:,|\\s)\\s*act\\s+(?:[IVX]+|\\d+)\\b", "").replaceAll("^[\\s,:-]+|[\\s,:-]+$", "");
                    if (work.isEmpty()) work = left;
                    if (movement.isEmpty()) movement = right;
                    multiMovement = true;
                }
            } else {
                Matcher dm = DASH_MOVEMENT.matcher(workingTitle);
                if (dm.matches()) {
                    work = dm.group(1).trim();
                    if (movement.isEmpty()) movement = dm.group(2).trim();
                    multiMovement = true;
                }
            }
        } else if (!work.isEmpty() && movement.isEmpty()) {
            // tagWork exists (e.g. from Qobuz), derive clean movement from title by stripping tagWork prefix if duplicated.
            String stripped = stripWorkPrefix(workingTitle, work);
            if (!stripped.equals(workingTitle) && !stripped.isEmpty()) {
                movement = stripped;
                multiMovement = true;
            } else if (!workingTitle.equalsIgnoreCase(work)) {
                movement = workingTitle;
                multiMovement = true;
            }
        }

        if (work.isEmpty()) {
            int[] head = movementHead(workingTitle);
            if (head != null) {
                movementOnly = true;
                movementIndex = head[0];
                if (movement.isEmpty()) movement = workingTitle;
                multiMovement = true;
                work = workingTitle.isEmpty() ? "未知作品" : workingTitle;
            } else {
                work = workingTitle.isEmpty() ? (track.album.isEmpty() ? "未知作品" : track.album) : workingTitle;
            }
        }
        if (!movementOnly) {
            String adopted = adoptAlbumCatalogue(work, track.album);
            if (!adopted.equals(work)) {
                if (movement.isEmpty() || movement.equalsIgnoreCase(work)) movement = work;
                work = adopted;
                multiMovement = true;
            }
        }

        // 4. Separate Performers (Conductors, Ensembles, Soloists)
        List<String> soloists = new ArrayList<>();
        Set<String> seenPerformers = new LinkedHashSet<>();
        // Reserve explicit roles before classifying the same names in the free-form artist credit.
        String conductor = taggedPerformers(tagConductor, seenPerformers);
        String ensemble = taggedPerformers(tagEnsemble, seenPerformers);

        String rawCredits = track.artist;
        String albumArtist = p.optString("album_artist").trim();
        if (!albumArtist.isEmpty() && !albumArtist.equalsIgnoreCase("Various Artists")
                && !rawCredits.toLowerCase(Locale.ROOT).contains(albumArtist.toLowerCase(Locale.ROOT))) {
            rawCredits = rawCredits.isEmpty() ? albumArtist : rawCredits + " ; " + albumArtist;
        }
        for (String credit : splitClassicalCredits(rawCredits)) {
            String clean = stripRoleAnnotation(credit);
            if (clean.isEmpty()) continue;
            // Skip if this credit is purely the composer (unless it's the only artist and no other performer exists)
            String[] creditComp = matchKnownComposer(clean);
            if (creditComp != null && creditComp[0].equals(composerKey)) continue;
            String key = fold(clean);
            if (!seenPerformers.add(key)) continue;

            if (CHOIR_PATTERN.matcher(credit).find() || ENSEMBLE_PATTERN.matcher(credit).find()) {
                if (ensemble.isEmpty()) ensemble = clean;
                else ensemble += " / " + clean;
            } else if (CONDUCTOR_HINT.matcher(credit).find() || KNOWN_CONDUCTORS.matcher(clean).find()) {
                if (conductor.isEmpty()) conductor = clean;
                else conductor += " / " + clean;
            } else {
                soloists.add(clean);
            }
        }

        StringBuilder perf = new StringBuilder();
        for (String s : soloists) {
            if (perf.length() > 0) perf.append(" · ");
            perf.append(displayPerformer(s));
        }
        if (!conductor.isEmpty() && !perf.toString().contains(conductor)) {
            if (perf.length() > 0) perf.append(" · ");
            perf.append(displayPerformer(conductor));
        }
        if (!ensemble.isEmpty() && !perf.toString().contains(ensemble)) {
            if (perf.length() > 0) perf.append(" · ");
            perf.append(displayPerformer(ensemble));
        }
        if (perf.length() == 0 && !track.artist.isEmpty()) {
            perf.append(track.artist.trim());
        }

        String workKey = buildWorkKey(composerKey, work);
        return new ParsedWork(composerKey, composer, workKey, work, movement,
                conductor, ensemble, perf.toString(), discSubtitle, multiMovement, movementIndex, movementOnly, soloists);
    }

    /** @return {index, unused} when the whole title is a movement label, otherwise null. Index 0 means unnumbered tempo. */
    private static int[] movementHead(String title) {
        if (title == null) return null;
        String trimmed = title.trim();
        if (trimmed.isEmpty() || trimmed.length() > 96 || CATALOGUE_CODE.matcher(trimmed).find()) return null;
        Matcher m = MOVEMENT_HEAD.matcher(trimmed);
        if (m.matches()) {
            String body = m.group(5) == null ? "" : m.group(5).trim();
            if (WORK_FORM.matcher(body).find()) return null;
            if (m.group(1) != null) {
                Integer idx = ROMAN_INDEX.get(m.group(1).toLowerCase(Locale.ROOT));
                return idx == null ? null : new int[]{idx};
            }
            if (m.group(2) != null) {
                String token = m.group(2);
                boolean digits = true;
                for (int i = 0; i < token.length(); i++) {
                    if (!Character.isDigit(token.charAt(i))) {
                        digits = false;
                        break;
                    }
                }
                if (digits) {
                    int idx = Integer.parseInt(token);
                    return idx > 0 ? new int[]{idx} : null;
                }
                Integer idx = CN_INDEX.get(token);
                return idx == null ? null : new int[]{idx};
            }
            if (m.group(3) != null) {
                if (body.matches("(?i)in\\b.*")) return null;
                return new int[]{Integer.parseInt(m.group(3))};
            }
            if (m.group(4) != null && TEMPO_START.matcher(body).find()) {
                return new int[]{Integer.parseInt(m.group(4))};
            }
            return null;
        }
        if (TEMPO_START.matcher(trimmed).find() && !WORK_FORM.matcher(trimmed).find()) return new int[]{0};
        return null;
    }

    private static String stripWorkPrefix(String title, String work) {
        String lowerTitle = title.toLowerCase(Locale.ROOT);
        String lowerWork = work.toLowerCase(Locale.ROOT);
        if (lowerTitle.startsWith(lowerWork) && title.length() > work.length()) {
            String tail = title.substring(work.length()).replaceFirst("^[\\s:：\\-–—/]+", "").trim();
            if (!tail.isEmpty()) return tail;
        }
        return title;
    }

    private static final Pattern CREDIT_SPLIT = Pattern.compile("\\s*(?:;|；|~|、|\\s/\\s|,|，)\\s*");
    private static final Pattern ROLE_SUFFIX = Pattern.compile(
            "(?i)\\s*\\((?:conductor|orchestra|ensemble|piano|violin|cello|soprano|tenor|baritone|soloist|指挥|钢琴|小提琴|大提琴|乐团)\\)\\s*$");
    private static final Pattern NO_BEFORE = Pattern.compile("(?i)\\bno\\.?\\s*(\\d+)\\b");
    private static final Pattern PARENS = Pattern.compile("\\([^)]*\\)");
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9\\u4e00-\\u9fff]+");
    private static final Pattern SLASH_SPLIT = Pattern.compile("\\s*/\\s*");

    private static List<String> splitClassicalCredits(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String chunk : CREDIT_SPLIT.split(raw)) {
            String trimmed = chunk.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }

    private static String stripRoleAnnotation(String credit) {
        return ROLE_SUFFIX.matcher(credit).replaceFirst("").trim();
    }

    private static String taggedPerformers(String raw, Set<String> seen) {
        if (raw.isEmpty()) return "";
        List<String> names = new ArrayList<>();
        for (String part : SLASH_SPLIT.split(raw)) {
            for (String credit : splitClassicalCredits(part)) {
                String name = stripRoleAnnotation(credit);
                if (!name.isEmpty() && seen.add(fold(name))) names.add(name);
            }
        }
        return String.join(" / ", names);
    }

    private static String displayPerformer(String name) {
        switch (fold(name)) {
            case "emanuel ax": return "艾克斯 · " + name;
            case "seiji ozawa": return "小泽征尔 · " + name;
            case "hans graf": return "汉斯·格拉夫 · " + name;
            case "phoenix chorale": return "凤凰合唱团 · " + name;
            default: return name;
        }
    }

    /**
     * Canonical work key so two recordings of the same piece (even with slight wording differences like
     * "Symphony No. 5 in C minor, Op. 67" vs "Symphony No. 5, Op. 67") merge under one Work!
     */
    static String buildWorkKey(String composerKey, String workTitle) {
        String comp = composerKey == null || composerKey.isEmpty() ? "unknown" : composerKey;
        String clean = workTitle == null ? "" : workTitle.trim();
        Matcher m = CATALOGUE_CODE.matcher(clean);
        if (m.find() && !comp.equals("unknown")) {
            String code = SPACES.matcher(m.group(1).toLowerCase(Locale.ROOT)).replaceAll("")
                    .replace(".", "")
                    .replace(",", "#");
            code = code.startsWith("kv") && code.length() > 2 && Character.isDigit(code.charAt(2))
                    ? "k" + code.substring(2) : code;
            Matcher numBefore = NO_BEFORE.matcher(clean.substring(0, m.start()));
            Matcher numAfter = NO_BEFORE.matcher(clean.substring(m.end()));
            String subNum = "";
            if (!code.contains("no")) {
                String lower = clean.toLowerCase(Locale.ROOT);
                boolean large = lower.contains("symphon") || lower.contains("concerto")
                        || lower.contains("交响") || lower.contains("协奏");
                if (!large && numBefore.find()) subNum = "#no" + numBefore.group(1);
                else if (!large && numAfter.find()) subNum = "#no" + numAfter.group(1);
            }
            return comp + "::cat:" + code + subNum;
        }
        String normTitle = SPACES.matcher(
                NON_ALNUM.matcher(PARENS.matcher(clean.toLowerCase(Locale.ROOT)).replaceAll(" ")).replaceAll(" ").trim()
        ).replaceAll(" ");
        return comp + "::title:" + normTitle;
    }

    // ───────────── Catalogue Aggregation (Composers / Works / Versions / Performers) ─────────────

    static final class PerformanceEntry {
        final String key;
        final String album;
        final String performerLine;
        final String year;
        final String label;
        final int disc;
        final long totalDurationSeconds;
        final List<TidalClient.Track> tracks = new ArrayList<>();
        final List<String> movementLabels = new ArrayList<>();
        final List<PerformerEntry> contributors = new ArrayList<>();

        PerformanceEntry(String key, String album, String performerLine, String year, String label, int disc,
                         long totalDurationSeconds) {
            this.key = key;
            this.album = album;
            this.performerLine = performerLine;
            this.year = year;
            this.label = label;
            this.disc = disc;
            this.totalDurationSeconds = totalDurationSeconds;
        }

        TidalClient.Track sample() {
            return tracks.isEmpty() ? null : tracks.get(0);
        }

        boolean rehearsal() {
            return key.endsWith("\0rehearsal");
        }

        String editionMeta() {
            StringBuilder sb = new StringBuilder();
            if (rehearsal()) sb.append("排练录音");
            if (!year.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append("标签年份 ").append(year);
            }
            if (!label.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(label);
            }
            if (!album.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(album);
            }
            return sb.toString();
        }
    }

    // "Violin Concerto No. 4, Op. 8 No. 4: II. Largo" contains three numbers.
    // Only use a movement marker at the start of a section, never an album track number.
    private static final Pattern SECTION_NUMBER = Pattern.compile(
            "(?i)(?:^|:|\\s[-–—])\\s*(?:([ivx]+|\\d{1,2})[.、:)]|第([一二三四五六七八九十]|\\d{1,2})乐章)");

    /** Zero means absent, -1 means incompatible metadata. Neither authorizes a complete cycle. */
    static int explicitMovementNumber(TidalClient.Track track, String label) {
        int found = 0;
        for (String raw : new String[]{track.payload.optString("part"), track.payload.optString("movementLabel"),
                label, track.title, track.rawOrigTitle()}) {
            String value = Normalizer.normalize(raw, Normalizer.Form.NFKC);
            Matcher marker = SECTION_NUMBER.matcher(value);
            while (marker.find()) {
                if (marker.start() == 0 && marker.group(1) != null && Character.isDigit(marker.group(1).charAt(0))
                        && CATALOGUE_CODE.matcher(value).find()) continue;
                String token = marker.group(1) == null ? marker.group(2) : marker.group(1);
                int n = Character.isDigit(token.charAt(0)) ? Integer.parseInt(token)
                        : ROMAN_INDEX.getOrDefault(token.toLowerCase(Locale.ROOT), CN_INDEX.getOrDefault(token, 0));
                if (n <= 0 || found > 0 && found != n) return -1;
                found = n;
            }
        }
        return found;
    }

    /**
     * Match a pair of performances by musical identity, never by track position.
     * A split movement, a repeated title or a conflicting number is left for manual selection.
     */
    static final class MovementAlignment {
        final int[] rightForLeft;
        final int[] leftForRight;
        int matched;

        MovementAlignment(PerformanceEntry left, PerformanceEntry right) {
            this(left.movementLabels, right.movementLabels, left.tracks, right.tracks);
        }

        MovementAlignment(List<String> left, List<String> right) {
            this(left, right, Collections.emptyList(), Collections.emptyList());
        }

        private MovementAlignment(List<String> left, List<String> right, List<TidalClient.Track> leftTracks,
                                  List<TidalClient.Track> rightTracks) {
            MovementIndex a = new MovementIndex(left, leftTracks);
            MovementIndex b = new MovementIndex(right, rightTracks);
            rightForLeft = new int[left.size()];
            leftForRight = new int[right.size()];
            Arrays.fill(rightForLeft, -1);
            Arrays.fill(leftForRight, -1);
            for (int i = 0; i < left.size(); i++) {
                int number = a.numbers[i];
                if (number == 0 || a.byNumber.get(number) != i) continue;
                Integer j = b.byNumber.get(number);
                if (j != null && j >= 0) pair(i, j);
            }
            for (int i = 0; i < left.size(); i++) {
                if (rightForLeft[i] >= 0 || !a.unique(i)) continue;
                Integer j = b.byName.get(a.names[i]);
                if (j == null || j < 0 || leftForRight[j] >= 0 || !b.unique(j)) continue;
                if (a.numbers[i] == 0 || b.numbers[j] == 0) pair(i, j);
            }
        }

        private void pair(int i, int j) {
            rightForLeft[i] = j;
            leftForRight[j] = i;
            matched++;
        }
    }

    private static final class MovementIndex {
        final int[] numbers;
        final String[] names;
        final Map<Integer, Integer> byNumber = new HashMap<>();
        final Map<String, Integer> byName = new HashMap<>();

        MovementIndex(List<String> labels, List<TidalClient.Track> tracks) {
            numbers = new int[labels.size()];
            names = new String[labels.size()];
            for (int i = 0; i < labels.size(); i++) {
                String label = labels.get(i);
                int[] head = movementHead(label);
                int number = head == null ? 0 : head[0];
                if (i < tracks.size()) {
                    int explicit = explicitMovementNumber(tracks.get(i), label);
                    if (explicit < 0 || explicit > 0 && number > 0 && number != explicit) {
                        names[i] = "";
                        continue;
                    }
                    if (explicit > 0) number = explicit;
                }
                if (number > 0) byNumber.put(number, byNumber.containsKey(number) ? -1 : i);
                numbers[i] = number;
                String name = NON_ALNUM.matcher(asciiFold(number > 0 ? movementBody(label) : label))
                        .replaceAll(" ").trim();
                if (!name.isEmpty()) byName.put(name, byName.containsKey(name) ? -1 : i);
                names[i] = name;
            }
        }

        boolean unique(int i) {
            return !names[i].isEmpty() && byName.get(names[i]) == i
                    && (numbers[i] == 0 || byNumber.get(numbers[i]) == i);
        }
    }

    static final class WorkEntry {
        final String key;
        final String title;
        final String composerKey;
        final String composer;
        final List<PerformanceEntry> performances = new ArrayList<>();

        WorkEntry(String key, String title, String composerKey, String composer) {
            this.key = key;
            this.title = title;
            this.composerKey = composerKey;
            this.composer = composer;
        }

        int totalTracks() {
            int n = 0;
            for (PerformanceEntry p : performances) n += p.tracks.size();
            return n;
        }

        TidalClient.Track sample() {
            for (PerformanceEntry p : performances) {
                if (p.sample() != null) return p.sample();
            }
            return null;
        }

        PerformanceEntry recordingBy(String performerKey) {
            if (performerKey != null) {
                for (PerformanceEntry p : performances) {
                    for (PerformerEntry entry : p.contributors) {
                        if (performerKey.equals(entry.key)) return p;
                    }
                }
            }
            return null;
        }

        boolean hasMultipleMovements() {
            for (PerformanceEntry p : performances) {
                if (p.tracks.size() > 1) return true;
            }
            return false;
        }

        String movementCountLabel() {
            if (performances.isEmpty()) return "";
            int min = Integer.MAX_VALUE;
            int max = 0;
            for (PerformanceEntry p : performances) {
                min = Math.min(min, p.tracks.size());
                max = Math.max(max, p.tracks.size());
            }
            if (min != max) return min + "–" + max + " 轨";
            return max > 1 ? max + " 乐章" : "单轨";
        }

        List<TidalClient.Track> primaryTracks() {
            return performances.isEmpty() ? Collections.emptyList() : performances.get(0).tracks;
        }
    }

    static final class ComposerEntry {
        final String key;
        final String name;
        final List<WorkEntry> works = new ArrayList<>();
        int trackCount;

        ComposerEntry(String key, String name) {
            this.key = key;
            this.name = name;
        }

        TidalClient.Track sample() {
            for (WorkEntry w : works) {
                if (w.sample() != null) return w.sample();
            }
            return null;
        }
    }

    static final class PerformerEntry {
        final String key;
        final String name;
        /** "指挥", "乐团" or "演绎". */
        final String role;
        final List<WorkEntry> works = new ArrayList<>();
        final List<TidalClient.Track> tracks = new ArrayList<>();

        PerformerEntry(String key, String name, String role) {
            this.key = key;
            this.name = name;
            this.role = role;
        }

        TidalClient.Track sample() {
            return tracks.isEmpty() ? null : tracks.get(0);
        }
    }

    static final class Catalogue {
        final List<TidalClient.Track> classicalTracks = new ArrayList<>();
        final List<ComposerEntry> composers = new ArrayList<>();
        final List<WorkEntry> works = new ArrayList<>();
        final List<PerformerEntry> performers = new ArrayList<>();
        final List<LocalLibrary.LocalGroup> albums = new ArrayList<>();
        final Map<String, ComposerEntry> composerByKey = new LinkedHashMap<>();
        final Map<String, WorkEntry> workByKey = new LinkedHashMap<>();
        final Map<String, PerformerEntry> performerByKey = new LinkedHashMap<>();
    }

    private static String retargetComposer(String workKey, String composerKey) {
        String comp = composerKey == null || composerKey.isEmpty() ? "unknown" : composerKey;
        if (workKey == null || workKey.isEmpty()) return comp + "::title:";
        int sep = workKey.indexOf("::");
        if (sep < 0) return buildWorkKey(comp, workKey);
        return comp + workKey.substring(sep);
    }

    /**
     * Movement-only titles ("II. Largo") are not works. Within one album side, a movement index that
     * restarts (III then I) begins the next work, so shared tempo names stay inside their own concerto.
     */
    private static void refineMovementGroups(List<TidalClient.Track> tracks, Map<Long, ParsedWork> parsedMap,
                                             Map<TidalClient.Track, String> editions) {
        List<ParsedWork> parallel = new ArrayList<>(tracks.size());
        for (TidalClient.Track t : tracks) parallel.add(parsedMap.get(t.id));
        refineMovementGroups(tracks, parallel, editions);
        for (int i = 0; i < tracks.size(); i++) {
            if (parallel.get(i) != null) parsedMap.put(tracks.get(i).id, parallel.get(i));
        }
    }

    static void refineMovementGroups(List<TidalClient.Track> tracks, List<ParsedWork> parsed) {
        refineMovementGroups(tracks, parsed, Collections.emptyMap());
    }

    private static void refineMovementGroups(List<TidalClient.Track> tracks, List<ParsedWork> parsed,
                                             Map<TidalClient.Track, String> editions) {
        if (tracks == null || parsed == null || tracks.isEmpty()) return;
        Map<String, List<Integer>> byDisc = new LinkedHashMap<>();
        for (int i = 0; i < tracks.size() && i < parsed.size(); i++) {
            ParsedWork pw = parsed.get(i);
            if (pw == null || !pw.movementOnly) continue;
            TidalClient.Track t = tracks.get(i);
            String key = fold(t.album) + "\0" + fold(t.payload.optString("album_artist")) + editions.getOrDefault(t, "");
            List<Integer> list = byDisc.get(key);
            if (list == null) {
                list = new ArrayList<>();
                byDisc.put(key, list);
            }
            list.add(i);
        }
        Map<String, List<int[]>> byAlbum = new LinkedHashMap<>();
        for (List<Integer> idxs : byDisc.values()) {
            idxs.sort((a, b) -> {
                int c = Integer.compare(discNumber(tracks.get(a)), discNumber(tracks.get(b)));
                if (c != 0) return c;
                int n = Integer.compare(trackNumber(tracks.get(a)), trackNumber(tracks.get(b)));
                return n != 0 ? n : Integer.compare(a, b);
            });
            List<Integer> current = new ArrayList<>();
            int last = 0;
            List<int[]> clusters = new ArrayList<>();
            for (int pos = 0; pos <= idxs.size(); pos++) {
                int mov = pos < idxs.size() ? parsed.get(idxs.get(pos)).movementIndex : 0;
                String body = pos < idxs.size() ? movementBody(tracks.get(idxs.get(pos)).title) : "";
                boolean split = pos == idxs.size()
                        || (!current.isEmpty() && ((mov > 0 && last > 0 && mov <= last)
                        || opensNewCycle(body, current, tracks)));
                if (split && !current.isEmpty()) {
                    int[] arr = new int[current.size()];
                    for (int i = 0; i < current.size(); i++) arr[i] = current.get(i);
                    clusters.add(arr);
                    current = new ArrayList<>();
                    last = 0;
                }
                if (pos == idxs.size()) break;
                current.add(idxs.get(pos));
                if (mov > 0) last = mov;
            }
            if (clusters.isEmpty()) continue;
            TidalClient.Track sample = tracks.get(clusters.get(0)[0]);
            String albumKey = fold(sample.album) + "\0" + fold(sample.payload.optString("album_artist"))
                    + editions.getOrDefault(sample, "");
            List<int[]> store = byAlbum.get(albumKey);
            if (store == null) {
                store = new ArrayList<>();
                byAlbum.put(albumKey, store);
            }
            store.addAll(clusters);
        }
        for (List<int[]> clusters : byAlbum.values()) {
            clusters.sort((a, b) -> {
                int c = Integer.compare(discNumber(tracks.get(a[0])), discNumber(tracks.get(b[0])));
                if (c != 0) return c;
                return Integer.compare(trackNumber(tracks.get(a[0])), trackNumber(tracks.get(b[0])));
            });
            for (int n = 0; n < clusters.size(); n++) {
                applyMovementCluster(tracks, parsed, clusters.get(n), n + 1, clusters.size());
            }
        }
    }

    private static void applyMovementCluster(List<TidalClient.Track> tracks, List<ParsedWork> parsed,
                                             int[] cluster, int ordinal, int total) {
        TidalClient.Track first = tracks.get(cluster[0]);
        ParsedWork sample = parsed.get(cluster[0]);
        String tagged = "";
        for (int idx : cluster) {
            String candidate = tracks.get(idx).payload.optString("work").trim();
            if (!candidate.isEmpty() && movementHead(candidate) == null) {
                tagged = candidate;
                break;
            }
        }
        String subtitle = sample.discSubtitle == null ? "" : sample.discSubtitle.trim();
        boolean genericSub = subtitle.isEmpty()
                || GENERIC_DISC.matcher(subtitle).matches()
                || subtitle.equalsIgnoreCase(first.album);
        String season = seasonName(tracks, cluster);
        String album = cleanAlbumTitle(first.album);
        String title;
        boolean keepCatalogueKey;
        if (!tagged.isEmpty()) {
            title = tagged;
            keepCatalogueKey = true;
        } else if (!genericSub) {
            title = subtitle;
            keepCatalogueKey = true;
        } else if (season != null) {
            title = season;
            keepCatalogueKey = true;
        } else if (total == 1 && !album.isEmpty()) {
            title = album;
            keepCatalogueKey = true;
        } else if (nickname(tracks, cluster) != null) {
            title = nickname(tracks, cluster);
            keepCatalogueKey = false;
        } else if (!album.isEmpty()) {
            title = album + " · 第" + ordinal + "部";
            keepCatalogueKey = false;
        } else {
            title = "第" + ordinal + "部";
            keepCatalogueKey = false;
        }
        String compKey = sample.composerKey;
        String compName = sample.composer;
        if (compKey.isEmpty() && season != null) {
            compKey = "vivaldi";
            compName = "维瓦尔第 · Antonio Vivaldi";
        }
        String keyComposer = compKey.isEmpty() ? "work" : compKey;
        String key = buildWorkKey(keyComposer, title);
        if (!keepCatalogueKey || !key.contains("::cat:")) {
            key = buildWorkKey(keyComposer, title) + "::" + fold(first.album) + "#" + ordinal;
        }
        if (compKey.isEmpty()) key = retargetComposer(key, "unknown");
        boolean multi = cluster.length > 1;
        for (int idx : cluster) {
            ParsedWork pw = parsed.get(idx);
            parsed.set(idx, pw.rebound(
                    compKey.isEmpty() ? pw.composerKey : compKey,
                    compName.isEmpty() ? pw.composer : compName,
                    key, title, multi));
        }
    }

    private static String seasonName(List<TidalClient.Track> tracks, int[] cluster) {
        if (cluster.length < 3) return null;
        String a = movementBody(tracks.get(cluster[0]).title);
        String b = movementBody(tracks.get(cluster[1]).title);
        String c = movementBody(tracks.get(cluster[2]).title);
        if ("allegro".equals(a) && b.startsWith("largo") && c.contains("pastorale")) {
            return "春 · La Primavera, RV 269";
        }
        if (a.contains("non molto") && b.startsWith("adagio") && c.contains("presto")) {
            return "夏 · L'estate, RV 315";
        }
        if ("allegro".equals(a) && b.contains("adagio molto") && "allegro".equals(c)) {
            return "秋 · L'autunno, RV 293";
        }
        if (a.contains("non molto") && b.startsWith("largo") && "allegro".equals(c)) {
            return "冬 · L'inverno, RV 297";
        }
        return null;
    }

    private static String nickname(List<TidalClient.Track> tracks, int[] cluster) {
        for (int idx : cluster) {
            if (movementBody(tracks.get(idx).title).contains("capriccio")) return "随想协奏曲";
        }
        return null;
    }

    private static String movementBody(String title) {
        if (title == null) return "";
        Matcher m = MOVEMENT_HEAD.matcher(title.trim());
        if (m.matches() && m.group(5) != null && !m.group(5).trim().isEmpty()) return fold(m.group(5));
        return fold(title);
    }

    private static String asciiFold(String value) {
        String normalized = Normalizer.normalize(value == null ? "" : value, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (Character.getType(ch) != Character.NON_SPACING_MARK) out.append(ch);
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    /** Opening movement after later dances starts another cycle. Bare preludes and fugues stay put. */
    private static boolean opensNewCycle(String body, List<Integer> current, List<TidalClient.Track> tracks) {
        if (current == null || current.isEmpty()) return false;
        String folded = asciiFold(body);
        if (folded.contains("fugue") || folded.contains("fuga") || folded.contains("赋格")) return false;
        if (!OPENING_MOVEMENT.matcher(folded).find()) return false;
        for (int idx : current) {
            if (INTERIOR_DANCE.matcher(asciiFold(movementBody(tracks.get(idx).title))).find()) return true;
        }
        return false;
    }

    /** "Requiem (Introitus)" on an album that names one catalogue work joins that work. */
    private static String adoptAlbumCatalogue(String work, String album) {
        if (work == null || work.isEmpty() || album == null || album.isEmpty()) return work == null ? "" : work;
        // Only the Mozart sonata on this release carries K. 454.
        if (album.trim().equalsIgnoreCase("Tartini: Violin Sonata \"Devil's Trill\" - Mozart: Violin Sonata, K. 454")) {
            String tartini = "Violin Sonata in G Minor \"Devil's Trill\"";
            if (tartini.equalsIgnoreCase(work) || (tartini + ", K. 454").equalsIgnoreCase(work)) return tartini + ", B. g5";
            return work;
        }
        if (CATALOGUE_CODE.matcher(work).find() || hasMultipleComposerPrefixes(album)) return work;
        if (java.util.regex.Pattern.compile(
                "(?i)\\b(?:op|bwv|kv?|rv|hwv|woo|h|s|d)\\.?\\s*\\d+[a-z]?\\s*[-–—]\\s*\\d+").matcher(album).find()) {
            return work;
        }
        Matcher codes = CATALOGUE_CODE.matcher(album);
        String only = null;
        int count = 0;
        while (codes.find()) {
            count++;
            only = codes.group(1);
            if (count > 1) return work;
        }
        if (count != 1) return work;
        boolean section = sharesLongWord(work, album)
                || work.matches("(?i).*(?:^|\\b)(aria|variation|variatio|kyrie|gloria|credo|sanctus|benedictus|agnus|osanna|introitus)(?:\\b|$).*");
        boolean mass = album.matches("(?i).*(mass|missa|requiem|弥撒|安魂).*")
                && work.matches("(?i).*(kyrie|gloria|credo|sanctus|benedictus|agnus|osanna|introitus).*");
        if (!section && !mass) return work;
        String cleaned = cleanAlbumTitle(album);
        if (CATALOGUE_CODE.matcher(cleaned).find()) return cleaned;
        return work + ", " + only;
    }

    private static boolean sharesLongWord(String left, String right) {
        java.util.Set<String> words = new java.util.HashSet<>();
        Matcher matcher = java.util.regex.Pattern.compile("[A-Za-z]{5,}").matcher(left == null ? "" : left);
        while (matcher.find()) words.add(matcher.group().toLowerCase(Locale.ROOT));
        if (words.isEmpty()) return false;
        matcher = java.util.regex.Pattern.compile("[A-Za-z]{5,}").matcher(right == null ? "" : right);
        while (matcher.find()) {
            if (words.contains(matcher.group().toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private static String cleanAlbumTitle(String album) {
        if (album == null || hasMultipleComposerPrefixes(album)) return "";
        String trimmed = album.trim();
        int colon = trimmed.indexOf(':');
        if (colon < 0) colon = trimmed.indexOf('：');
        if (colon > 1 && colon < 40 && matchKnownComposer(trimmed.substring(0, colon).trim()) != null) {
            trimmed = trimmed.substring(colon + 1).trim();
        }
        if (matchKnownComposer(trimmed) != null) return "";
        return trimmed;
    }

    /** Builds the complete Classical 4D catalogue from a list of library tracks. */
    static Catalogue buildCatalogue(List<TidalClient.Track> allTracks) {
        return buildCatalogue(allTracks, false, null);
    }

    /** Builds the Classical 4D catalogue from tracks already belonging to the standalone Classical source. */
    static Catalogue buildCatalogueFromClassicalTracks(List<TidalClient.Track> classicalOnly) {
        return buildCatalogueFromClassicalTracks(classicalOnly, null);
    }

    static Catalogue buildCatalogueFromClassicalTracks(List<TidalClient.Track> classicalOnly,
                                                       ClassicalRelease.Directory releases) {
        return buildCatalogue(classicalOnly, true, releases);
    }

    private static Catalogue buildCatalogue(List<TidalClient.Track> allTracks, boolean assumeAllClassical,
                                            ClassicalRelease.Directory releases) {
        Catalogue cat = new Catalogue();
        if (allTracks == null || allTracks.isEmpty()) return cat;

        // First pass: identify classical albums too (if majority of tracks or album genre is classical, whole album joins)
        Map<String, List<TidalClient.Track>> byAlbum = new LinkedHashMap<>();
        Map<String, Integer> albumClassicalHits = new HashMap<>();
        for (TidalClient.Track t : allTracks) {
            String albumKey = (t.album + "\0" + t.payload.optString("album_artist")).toLowerCase(Locale.ROOT);
            if (!t.album.isEmpty()) {
                List<TidalClient.Track> list = byAlbum.get(albumKey);
                if (list == null) {
                    list = new ArrayList<>();
                    byAlbum.put(albumKey, list);
                }
                list.add(t);
            }
            if (assumeAllClassical || isClassical(t)) {
                albumClassicalHits.put(albumKey, albumClassicalHits.getOrDefault(albumKey, 0) + 1);
            }
        }

        // Collect all classical tracks ordered by album/disc/track so movements stay naturally ordered
        Map<Long, ParsedWork> parsedMap = new HashMap<>();
        for (TidalClient.Track t : allTracks) {
            String albumKey = (t.album + "\0" + t.payload.optString("album_artist")).toLowerCase(Locale.ROOT);
            int hits = albumClassicalHits.getOrDefault(albumKey, 0);
            List<TidalClient.Track> siblings = byAlbum.get(albumKey);
            boolean wholeAlbumClassical = !t.album.isEmpty() && siblings != null && hits > 0 && hits * 2 >= siblings.size();
            if (assumeAllClassical || isClassical(t) || wholeAlbumClassical) {
                cat.classicalTracks.add(t);
                parsedMap.put(t.id, parse(t));
            }
        }
        if (cat.classicalTracks.isEmpty()) return cat;
        Map<TidalClient.Track, String> editions = releases == null
                ? Collections.emptyMap() : releases.editionSuffixes(cat.classicalTracks);
        refineMovementGroups(cat.classicalTracks, parsedMap, editions);

        // Don't silently assign the first composer's name to every untagged work on a compilation.
        Map<String, String[]> albumFallbackComposer = new HashMap<>();
        Set<String> mixedAlbums = new LinkedHashSet<>();
        for (TidalClient.Track t : cat.classicalTracks) {
            ParsedWork pw = parsedMap.get(t.id);
            if (pw != null && !pw.composerKey.isEmpty() && !t.album.isEmpty()) {
                String albumKey = (t.album + "\0" + t.payload.optString("album_artist")).toLowerCase(Locale.ROOT)
                        + editions.getOrDefault(t, "");
                String[] first = albumFallbackComposer.putIfAbsent(albumKey, new String[]{pw.composerKey, pw.composer});
                if (first != null && !first[0].equals(pw.composerKey)) mixedAlbums.add(albumKey);
            }
        }

        // Group tracks into Works -> Performances
        Map<String, Map<String, List<TidalClient.Track>>> workPerfTracks = new LinkedHashMap<>();
        for (TidalClient.Track t : cat.classicalTracks) {
            ParsedWork pw = parsedMap.get(t.id);
            String compKey = pw.composerKey;
            String compName = pw.composer;
            if (compKey.isEmpty() && !t.album.isEmpty()) {
                String albumKey = (t.album + "\0" + t.payload.optString("album_artist")).toLowerCase(Locale.ROOT)
                        + editions.getOrDefault(t, "");
                String[] fb = albumFallbackComposer.get(albumKey);
                if (fb != null && !mixedAlbums.contains(albumKey) && !isMixedRelease(t.album)
                        && !hasMultipleComposerPrefixes(t.album)) {
                    compKey = fb[0];
                    compName = fb[1];
                    pw = pw.rebound(compKey, compName, retargetComposer(pw.workKey, compKey), pw.work,
                            pw.multiMovementCandidate);
                    parsedMap.put(t.id, pw);
                }
            }
            if (compKey.isEmpty()) {
                compKey = "other_classical";
                compName = "其他古典作品";
            }

            WorkEntry work = cat.workByKey.get(pw.workKey);
            if (work == null) {
                work = new WorkEntry(pw.workKey, pw.work, compKey, compName);
                cat.workByKey.put(pw.workKey, work);
                cat.works.add(work);
            } else if (pw.work.length() > work.title.length() && work.title.length() < 18) {
                // Keep the more descriptive canonical title when available
            }

            ComposerEntry composer = cat.composerByKey.get(compKey);
            if (composer == null) {
                composer = new ComposerEntry(compKey, compName);
                cat.composerByKey.put(compKey, composer);
                cat.composers.add(composer);
            }
            if (!composer.works.contains(work)) composer.works.add(work);
            composer.trackCount++;

            String albumName = t.album == null ? "" : t.album.trim();
            String version = "";
            java.util.regex.Matcher edition = java.util.regex.Pattern
                    .compile("(?i)\\((?:19|20)\\d{2}\\s+(?:version|recording)\\)")
                    .matcher(t.title == null ? "" : t.title);
            if (edition.find()) version = "\0" + edition.group().toLowerCase(java.util.Locale.ROOT);
            if (REHEARSAL.matcher(t.title == null ? "" : t.title).find()) version += "\0rehearsal";
            String perfKey = (albumName.isEmpty() ? t.payload.optString("album_artist") : albumName)
                    .toLowerCase(java.util.Locale.ROOT) + editions.getOrDefault(t, "") + version;
            Map<String, List<TidalClient.Track>> perfs = workPerfTracks.computeIfAbsent(pw.workKey, k -> new LinkedHashMap<>());
            perfs.computeIfAbsent(perfKey, k -> new ArrayList<>()).add(t);
        }

        // Finalize PerformanceEntries sorted by disc + trackNumber
        Map<String, Set<String>> performerWorkSeen = new HashMap<>();
        for (WorkEntry work : cat.works) {
            Map<String, List<TidalClient.Track>> perfs = workPerfTracks.get(work.key);
            if (perfs == null) continue;
            for (Map.Entry<String, List<TidalClient.Track>> e : perfs.entrySet()) {
                List<TidalClient.Track> memberTracks = e.getValue();
                sortByAlbumOrder(memberTracks);
                TidalClient.Track first = memberTracks.get(0);
                ParsedWork pw = parsedMap.get(first.id);
                long dur = 0;
                ClassicalRelease.Tags tags = new ClassicalRelease.Tags();
                for (TidalClient.Track mt : memberTracks) {
                    // A partial sum would make an incompletely tagged recording look faster.
                    long seconds = mt.payload.optLong("duration");
                    dur = seconds > 0 && dur >= 0 ? dur + seconds : -1;
                    tags.add(mt);
                }
                PerformanceEntry perf = new PerformanceEntry(
                        e.getKey(),
                        first.album,
                        pw.performerLine,
                        tags.year(),
                        tags.label(),
                        first.payload.optInt("disc_number", first.payload.optInt("volumeNumber", 0)),
                        Math.max(0, dur)
                );
                for (int i = 0; i < memberTracks.size(); i++) {
                    TidalClient.Track mt = memberTracks.get(i);
                    ParsedWork mpw = parsedMap.get(mt.id);
                    perf.tracks.add(mt);
                    String mov = !mpw.movement.isEmpty() ? mpw.movement
                            : memberTracks.size() > 1 ? stripWorkPrefix(UiKit.displayTitle(mt), work.title)
                            : UiKit.displayTitle(mt);
                    perf.movementLabels.add(mov);
                }
                work.performances.add(perf);

                // Keep soloists navigable even when the recording also lists a conductor and orchestra.
                addPerformerRole(cat, performerWorkSeen, pw.conductor, "指挥", work, perf);
                addPerformerRole(cat, performerWorkSeen, pw.ensemble, "乐团", work, perf);
                for (String soloist : pw.soloists) {
                    addPerformerRole(cat, performerWorkSeen, soloist, "演绎", work, perf);
                }
                if (perf.contributors.isEmpty() && !pw.performerLine.isEmpty()) {
                    addPerformerRole(cat, performerWorkSeen, pw.performerLine, "演绎", work, perf);
                }
            }
            work.performances.sort((a, b) -> Boolean.compare(a.rehearsal(), b.rehearsal()));
        }

        // Build Classical Albums list
        Map<String, LocalLibrary.LocalGroup> albumGroups = new LinkedHashMap<>();
        for (TidalClient.Track t : cat.classicalTracks) {
            LocalLibrary.LocalGroup g = LocalLibrary.groupFor(t, 1);
            String groupKey = g.key + editions.getOrDefault(t, "");
            LocalLibrary.LocalGroup existing = albumGroups.get(groupKey);
            if (existing == null) {
                existing = new LocalLibrary.LocalGroup(groupKey, g.label, g.detail, 1);
                albumGroups.put(groupKey, existing);
                cat.albums.add(existing);
            }
            existing.members.add(t);
        }

        // Sort Composers: known composers with most works first, "other_classical" at the end
        cat.composers.sort((a, b) -> {
            if ("other_classical".equals(a.key) != "other_classical".equals(b.key)) {
                return "other_classical".equals(a.key) ? 1 : -1;
            }
            int byWorks = Integer.compare(b.works.size(), a.works.size());
            return byWorks != 0 ? byWorks : a.name.compareToIgnoreCase(b.name);
        });
        // Sort Works: multi-version works & multi-movement major works first, then alphabetically
        cat.works.sort((a, b) -> {
            int byPerf = Integer.compare(b.performances.size(), a.performances.size());
            if (byPerf != 0) return byPerf;
            int byComp = a.composer.compareToIgnoreCase(b.composer);
            return byComp != 0 ? byComp : a.title.compareToIgnoreCase(b.title);
        });
        // Sort Performers: Conductors & Ensembles by track count descending
        cat.performers.sort((a, b) -> {
            int byWorks = Integer.compare(b.works.size(), a.works.size());
            return byWorks != 0 ? byWorks : a.name.compareToIgnoreCase(b.name);
        });
        cat.albums.sort((a, b) -> a.label.compareToIgnoreCase(b.label));
        return cat;
    }

    private static void addPerformerRole(Catalogue cat, Map<String, Set<String>> seenWorks,
                                         String rawNames, String role, WorkEntry work,
                                         PerformanceEntry recording) {
        if (rawNames == null || rawNames.trim().isEmpty()) return;
        for (String item : SLASH_SPLIT.split(rawNames)) {
            String name = item.trim();
            if (name.isEmpty()) continue;
            String key = fold(name);
            PerformerEntry entry = cat.performerByKey.get(key);
            if (entry == null) {
                String resolvedRole = "乐团".equals(role) && CHOIR_PATTERN.matcher(name).find() ? "合唱团" : role;
                entry = new PerformerEntry(key, displayPerformer(name), resolvedRole);
                cat.performerByKey.put(key, entry);
                cat.performers.add(entry);
            }
            if (recording.contributors.contains(entry)) continue;
            recording.contributors.add(entry);
            Set<String> ws = seenWorks.computeIfAbsent(key, k -> new LinkedHashSet<>());
            if (ws.add(work.key)) entry.works.add(work);
            entry.tracks.addAll(recording.tracks);
        }
    }

    static void sortByAlbumOrder(List<TidalClient.Track> tracks) {
        tracks.sort(Comparator
                .comparingInt((TidalClient.Track t) -> discNumber(t))
                .thenComparingInt(ClassicalMeta::trackNumber)
                .thenComparing(t -> t.title));
    }

    private static int discNumber(TidalClient.Track t) {
        int d = t.payload.optInt("disc_number", t.payload.optInt("volumeNumber", 0));
        if (d > 0) return d;
        return parseLeadingInt(t.payload.optString("disc_number"), 1);
    }

    private static int trackNumber(TidalClient.Track t) {
        int n = t.payload.optInt("trackNumber", 0);
        if (n > 0) return n;
        return parseLeadingInt(t.payload.optString("track_number"), Integer.MAX_VALUE);
    }

    private static int parseLeadingInt(String raw, int fallback) {
        if (raw == null || raw.isEmpty()) return fallback;
        String head = raw.split("/", 2)[0].trim();
        try {
            return Integer.parseInt(head);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ───────────── Album Work Grouping (for Classical Albums & Multi-Disc Box Sets) ─────────────

    static final class WorkBlock {
        final int disc;
        final String discSubtitle;
        final String composer;
        final String workTitle;
        final boolean groupedWork;
        final List<TidalClient.Track> tracks = new ArrayList<>();
        final List<Integer> albumIndices = new ArrayList<>();
        final List<String> displayTitles = new ArrayList<>();

        WorkBlock(int disc, String discSubtitle, String composer, String workTitle, boolean groupedWork) {
            this.disc = disc;
            this.discSubtitle = discSubtitle;
            this.composer = composer;
            this.workTitle = workTitle;
            this.groupedWork = groupedWork;
        }
    }

    /**
     * Groups consecutive tracks of an album by (Disc, Work) when the album has multi-movement classical works.
     * Returns empty list if the album is not classical or has no multi-movement groupings worth folding.
     */
    static List<WorkBlock> groupAlbumByWork(List<TidalClient.Track> tracks) {
        if (tracks == null || tracks.size() < 2) return Collections.emptyList();
        int classicalCount = 0;
        List<ParsedWork> parsed = new ArrayList<>(tracks.size());
        for (TidalClient.Track t : tracks) {
            if (isClassical(t)) classicalCount++;
            parsed.add(parse(t));
        }
        if (classicalCount * 2 < tracks.size()) return Collections.emptyList();
        refineMovementGroups(tracks, parsed);

        List<WorkBlock> blocks = new ArrayList<>();
        boolean anyMultiMovement = false;
        for (int i = 0; i < tracks.size(); i++) {
            TidalClient.Track t = tracks.get(i);
            ParsedWork pw = parsed.get(i);
            int disc = Math.max(0, t.payload.optInt("disc_number", parseLeadingInt(t.payload.optString("disc_number"), 0)));
            WorkBlock prev = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
            if (prev != null && prev.disc == disc && prev.workTitle.equalsIgnoreCase(pw.work) && !pw.work.isEmpty()) {
                prev.tracks.add(t);
                prev.albumIndices.add(i);
                prev.displayTitles.add(pw.movement.isEmpty() ? stripWorkPrefix(UiKit.displayTitle(t), pw.work) : pw.movement);
                anyMultiMovement = true;
            } else {
                WorkBlock next = new WorkBlock(disc, pw.discSubtitle, pw.composer, pw.work, pw.multiMovementCandidate);
                next.tracks.add(t);
                next.albumIndices.add(i);
                next.displayTitles.add(pw.movement.isEmpty() ? UiKit.displayTitle(t) : pw.movement);
                blocks.add(next);
            }
        }
        // Finalize single-track blocks: if a block only has 1 track and no explicit movement, show full track title
        for (int i = 0; i < blocks.size(); i++) {
            WorkBlock b = blocks.get(i);
            if (b.tracks.size() > 1) {
                anyMultiMovement = true;
            } else if (!b.groupedWork) {
                b.displayTitles.set(0, UiKit.displayTitle(b.tracks.get(0)));
            }
        }
        return anyMultiMovement ? blocks : Collections.emptyList();
    }

    // ───────────── Work-Level Shuffle (Never splits symphony/concerto movements) ─────────────

    static List<TidalClient.Track> shuffleByWork(List<TidalClient.Track> tracks) {
        return shuffleByWork(tracks, new Random());
    }

    static List<TidalClient.Track> shuffleByWork(List<TidalClient.Track> tracks, Random random) {
        if (tracks == null || tracks.size() <= 1) return tracks == null ? Collections.emptyList() : new ArrayList<>(tracks);
        // Group tracks belonging to the same (workKey + album) while preserving movement order within each work
        List<ParsedWork> parsed = new ArrayList<>(tracks.size());
        for (TidalClient.Track t : tracks) parsed.add(parse(t));
        refineMovementGroups(tracks, parsed);
        Map<String, List<TidalClient.Track>> unitsMap = new LinkedHashMap<>();
        for (int i = 0; i < tracks.size(); i++) {
            TidalClient.Track t = tracks.get(i);
            ParsedWork pw = parsed.get(i);
            String unitKey = pw.workKey + "\0" + t.album.toLowerCase(Locale.ROOT) + "\0" + discNumber(t);
            unitsMap.computeIfAbsent(unitKey, k -> new ArrayList<>()).add(t);
        }
        List<List<TidalClient.Track>> units = new ArrayList<>(unitsMap.values());
        for (List<TidalClient.Track> unit : units) {
            if (unit.size() > 1) sortByAlbumOrder(unit);
        }
        Collections.shuffle(units, random);
        List<TidalClient.Track> result = new ArrayList<>(tracks.size());
        for (List<TidalClient.Track> unit : units) result.addAll(unit);
        return result;
    }

    // ───────────── Now Playing Structured Display ─────────────

    static final class NowPlayingInfo {
        final boolean classical;
        final String composer;
        final String primaryTitle;
        final String movement;
        final String performerLine;

        NowPlayingInfo(boolean classical, String composer, String primaryTitle, String movement, String performerLine) {
            this.classical = classical;
            this.composer = composer;
            this.primaryTitle = primaryTitle;
            this.movement = movement;
            this.performerLine = performerLine;
        }
    }

    static NowPlayingInfo nowPlayingInfo(TidalClient.Track track) {
        if (track == null || !isClassical(track)) {
            return new NowPlayingInfo(false, "", track == null ? "" : UiKit.displayTitle(track), "",
                    track == null ? "" : track.artist);
        }
        ParsedWork pw = parse(track);
        boolean hasDistinctMovement = !pw.movement.isEmpty() && !pw.movement.equalsIgnoreCase(pw.work);
        String primary = hasDistinctMovement ? pw.work : UiKit.displayTitle(track);
        String movement = hasDistinctMovement ? pw.movement : "";
        if (pw.movementOnly) {
            String album = cleanAlbumTitle(track.album);
            if (!album.isEmpty()) primary = album;
            movement = pw.movement.isEmpty() ? UiKit.displayTitle(track) : pw.movement;
        }
        String performer = !pw.performerLine.isEmpty() ? pw.performerLine : track.artist;
        return new NowPlayingInfo(true, pw.composer, primary, movement, performer);
    }

    // ───────────── Editorial Concert Hall Metadata (Eras, Lifespans, Catalogue Badges) ─────────────

    static final String ERA_BAROQUE = "巴洛克";
    static final String ERA_CLASSICAL = "古典主义";
    static final String ERA_ROMANTIC = "浪漫主义";
    static final String ERA_MODERN = "印象与现代";
    static final String[] ERA_ORDER = {ERA_BAROQUE, ERA_CLASSICAL, ERA_ROMANTIC, ERA_MODERN};

    static final class ComposerProfile {
        final String key;
        final String primaryName;
        final String secondaryName;
        final String era;
        final String years;

        ComposerProfile(String key, String primaryName, String secondaryName, String era, String years) {
            this.key = key == null ? "" : key;
            this.primaryName = primaryName == null ? "" : primaryName;
            this.secondaryName = secondaryName == null ? "" : secondaryName;
            this.era = era == null ? "" : era;
            this.years = years == null ? "" : years;
        }

        String eraAndYears() {
            if (!era.isEmpty() && !years.isEmpty()) return era + " · " + years;
            return !era.isEmpty() ? era : years;
        }
    }

    private static final Map<String, String[]> COMPOSER_META = new HashMap<>();
    static {
        // {era, lifespan}
        COMPOSER_META.put("monteverdi", new String[]{ERA_BAROQUE, "1567–1643"});
        COMPOSER_META.put("corelli", new String[]{ERA_BAROQUE, "1653–1713"});
        COMPOSER_META.put("pachelbel", new String[]{ERA_BAROQUE, "1653–1706"});
        COMPOSER_META.put("purcell", new String[]{ERA_BAROQUE, "1659–1695"});
        COMPOSER_META.put("tartini", new String[]{ERA_BAROQUE, "1692–1770"});
        COMPOSER_META.put("vivaldi", new String[]{ERA_BAROQUE, "1678–1741"});
        COMPOSER_META.put("telemann", new String[]{ERA_BAROQUE, "1681–1767"});
        COMPOSER_META.put("bach", new String[]{ERA_BAROQUE, "1685–1750"});
        COMPOSER_META.put("handel", new String[]{ERA_BAROQUE, "1685–1759"});
        COMPOSER_META.put("scarlatti", new String[]{ERA_BAROQUE, "1685–1757"});
        COMPOSER_META.put("cpe_bach", new String[]{ERA_CLASSICAL, "1714–1788"});
        COMPOSER_META.put("haydn", new String[]{ERA_CLASSICAL, "1732–1809"});
        COMPOSER_META.put("mozart", new String[]{ERA_CLASSICAL, "1756–1791"});
        COMPOSER_META.put("beethoven", new String[]{ERA_CLASSICAL, "1770–1827"});
        COMPOSER_META.put("field", new String[]{ERA_ROMANTIC, "1782–1837"});
        COMPOSER_META.put("paganini", new String[]{ERA_ROMANTIC, "1782–1840"});
        COMPOSER_META.put("rossini", new String[]{ERA_ROMANTIC, "1792–1868"});
        COMPOSER_META.put("schubert", new String[]{ERA_ROMANTIC, "1797–1828"});
        COMPOSER_META.put("berlioz", new String[]{ERA_ROMANTIC, "1803–1869"});
        COMPOSER_META.put("mendelssohn", new String[]{ERA_ROMANTIC, "1809–1847"});
        COMPOSER_META.put("chopin", new String[]{ERA_ROMANTIC, "1810–1849"});
        COMPOSER_META.put("schumann", new String[]{ERA_ROMANTIC, "1810–1856"});
        COMPOSER_META.put("liszt", new String[]{ERA_ROMANTIC, "1811–1886"});
        COMPOSER_META.put("wagner", new String[]{ERA_ROMANTIC, "1813–1883"});
        COMPOSER_META.put("verdi", new String[]{ERA_ROMANTIC, "1813–1901"});
        COMPOSER_META.put("clara_schumann", new String[]{ERA_ROMANTIC, "1819–1896"});
        COMPOSER_META.put("franck", new String[]{ERA_ROMANTIC, "1822–1890"});
        COMPOSER_META.put("bruckner", new String[]{ERA_ROMANTIC, "1824–1896"});
        COMPOSER_META.put("smetana", new String[]{ERA_ROMANTIC, "1824–1884"});
        COMPOSER_META.put("strauss_j", new String[]{ERA_ROMANTIC, "1825–1899"});
        COMPOSER_META.put("brahms", new String[]{ERA_ROMANTIC, "1833–1897"});
        COMPOSER_META.put("saint_saens", new String[]{ERA_ROMANTIC, "1835–1921"});
        COMPOSER_META.put("bizet", new String[]{ERA_ROMANTIC, "1838–1875"});
        COMPOSER_META.put("mussorgsky", new String[]{ERA_ROMANTIC, "1839–1881"});
        COMPOSER_META.put("tchaikovsky", new String[]{ERA_ROMANTIC, "1840–1893"});
        COMPOSER_META.put("dvorak", new String[]{ERA_ROMANTIC, "1841–1904"});
        COMPOSER_META.put("grieg", new String[]{ERA_ROMANTIC, "1843–1907"});
        COMPOSER_META.put("rimsky", new String[]{ERA_ROMANTIC, "1844–1908"});
        COMPOSER_META.put("faure", new String[]{ERA_ROMANTIC, "1845–1924"});
        COMPOSER_META.put("janacek", new String[]{ERA_MODERN, "1854–1928"});
        COMPOSER_META.put("elgar", new String[]{ERA_ROMANTIC, "1857–1934"});
        COMPOSER_META.put("puccini", new String[]{ERA_ROMANTIC, "1858–1924"});
        COMPOSER_META.put("mahler", new String[]{ERA_ROMANTIC, "1860–1911"});
        COMPOSER_META.put("debussy", new String[]{ERA_MODERN, "1862–1918"});
        COMPOSER_META.put("strauss_r", new String[]{ERA_ROMANTIC, "1864–1949"});
        COMPOSER_META.put("sibelius", new String[]{ERA_ROMANTIC, "1865–1957"});
        COMPOSER_META.put("satie", new String[]{ERA_MODERN, "1866–1925"});
        COMPOSER_META.put("scriabin", new String[]{ERA_MODERN, "1872–1915"});
        COMPOSER_META.put("vaughan_williams", new String[]{ERA_MODERN, "1872–1958"});
        COMPOSER_META.put("rachmaninoff", new String[]{ERA_ROMANTIC, "1873–1943"});
        COMPOSER_META.put("holst", new String[]{ERA_MODERN, "1874–1934"});
        COMPOSER_META.put("ravel", new String[]{ERA_MODERN, "1875–1937"});
        COMPOSER_META.put("bartok", new String[]{ERA_MODERN, "1881–1945"});
        COMPOSER_META.put("stravinsky", new String[]{ERA_MODERN, "1882–1971"});
        COMPOSER_META.put("prokofiev", new String[]{ERA_MODERN, "1891–1953"});
        COMPOSER_META.put("shostakovich", new String[]{ERA_MODERN, "1906–1975"});
        COMPOSER_META.put("messiaen", new String[]{ERA_MODERN, "1908–1992"});
        COMPOSER_META.put("britten", new String[]{ERA_MODERN, "1913–1976"});
        COMPOSER_META.put("tormis", new String[]{ERA_MODERN, "1930–2017"});
        COMPOSER_META.put("part", new String[]{ERA_MODERN, "1935–"});
        COMPOSER_META.put("he_zhanhao", new String[]{ERA_MODERN, "1933–"});
        COMPOSER_META.put("he-zhanhao", new String[]{ERA_MODERN, "1933–"});
        COMPOSER_META.put("chen_gang", new String[]{ERA_MODERN, "1935–"});
        COMPOSER_META.put("chen-gang", new String[]{ERA_MODERN, "1935–"});
        COMPOSER_META.put("strauss", new String[]{ERA_ROMANTIC, "1864–1949"});
        COMPOSER_META.put("saint-saens", new String[]{ERA_ROMANTIC, "1835–1921"});
        COMPOSER_META.put("vaughan-williams", new String[]{ERA_MODERN, "1872–1958"});
        COMPOSER_META.put("rimsky-korsakov", new String[]{ERA_ROMANTIC, "1844–1908"});
        COMPOSER_META.put("poulenc", new String[]{ERA_MODERN, "1899–1963"});
        COMPOSER_META.put("glass", new String[]{ERA_MODERN, "1937–"});
        COMPOSER_META.put("respighi", new String[]{ERA_MODERN, "1879–1936"});
        COMPOSER_META.put("delibes", new String[]{ERA_ROMANTIC, "1836–1891"});
        COMPOSER_META.put("adam", new String[]{ERA_ROMANTIC, "1803–1856"});
        COMPOSER_META.put("gorecki", new String[]{ERA_MODERN, "1933–2010"});
        COMPOSER_META.put("einaudi", new String[]{ERA_MODERN, "1955–"});
        COMPOSER_META.put("max-richter", new String[]{ERA_MODERN, "1966–"});
        COMPOSER_META.put("bruch", new String[]{ERA_ROMANTIC, "1838–1920"});
        COMPOSER_META.put("tilson_thomas", new String[]{ERA_MODERN, "1944–2026"});
        COMPOSER_META.put("boccherini", new String[]{ERA_CLASSICAL, "1743–1805"});
        COMPOSER_META.put("tartini", new String[]{ERA_BAROQUE, "1692–1770"});
    }

    static final String[] FORM_ORDER = {
            "交响曲", "协奏曲", "奏鸣曲", "室内乐", "独奏与组曲", "管弦与芭蕾", "声乐与歌剧", "宗教与合唱"
    };

    private static boolean containsAny(String hay, String... keys) {
        for (String k : keys) {
            if (hay.contains(k)) return true;
        }
        return false;
    }

    static String classifyWorkForm(String title) {
        if (title == null) return "";
        String s = title.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return "";
        if (containsAny(s, "交响曲", "交响诗", "交响变奏", "交响舞曲", "交响组曲", "symphony", "symphonic", "sinfonia")) {
            return "交响曲";
        }
        if (containsAny(s, "协奏曲", "小协奏曲", "大协奏曲", "concerto", "concertino")) {
            return "协奏曲";
        }
        if (containsAny(s, "四重奏", "三重奏", "五重奏", "六重奏", "七重奏", "八重奏", "二重奏", "室内乐",
                "quartet", "trio", "quintet", "sextet", "octet", "duo")) {
            return "室内乐";
        }
        if (containsAny(s, "奏鸣曲", "小奏鸣曲", "sonata", "sonatina")) {
            return "奏鸣曲";
        }
        if (containsAny(s, "弥撒", "安魂曲", "受难曲", "清唱剧", "康塔塔", "圣母悼歌", "圣母颂", "经文歌", "众赞歌", "圣咏",
                "弥赛亚", "诗篇", "赞美诗", "圣歌", "耶稣", "救主", "bwv 6",
                "mass", "requiem", "passion", "cantata", "oratorio", "stabat", "magnificat", "te deum", "ave maria",
                "messiah", "psalm", "hymn", "chorale", "salve", "vespers", "gloria", "kyrie", "credo", "agnus dei")) {
            return "宗教与合唱";
        }
        if (containsAny(s, "歌剧", "咏叹调", "序曲", "前奏曲与爱之死", "女武神", "特里斯坦", "莱茵的黄金", "齐格弗里德", "众神的黄昏",
                "帕西法尔", "罗恩格林", "汤豪瑟", "纽伦堡", "漂泊的荷兰人", "尼伯龙根", "奥赛罗", "托斯卡", "蝴蝶夫人",
                "波希米亚人", "图兰朵", "卡门", "茶花女", "魔笛", "费加罗", "唐璜", "弄臣", "阿依达",
                "艺术歌曲", "声乐", "合唱", "歌曲", "之歌", "民歌", "恋歌", "连篇歌曲", "幕",
                "opera", "aria", "lieder", "lied", "song", "chanson", "melodie", "mélodie", "overture", "vocalise")) {
            return "声乐与歌剧";
        }
        if (containsAny(s, "前奏曲", "赋格", "练习曲", "夜曲", "叙事曲", "谐谑曲", "圆舞曲", "玛祖卡", "波兰舞曲", "即兴曲",
                "变奏曲", "主题与变奏", "组曲", "帕蒂塔", "托卡塔", "幻想曲", "狂想曲", "创意曲", "平均律", "哥德堡",
                "音乐的奉献", "赋格的艺术", "镜子", "幽默曲", "无伴奏", "键盘", "管风琴", "羽管键琴", "钢琴",
                "大提琴组曲", "小提琴帕蒂塔", "prelude", "prélude", "fugue", "etude", "étude", "nocturne", "ballade",
                "scherzo", "waltz", "mazurka", "polonaise", "impromptu", "variations", "suite", "partita", "toccata",
                "fantasia", "rhapsody", "piano", "keyboard", "organ", "invention", "well-tempered", "goldberg",
                "bagatelle", "arabesque", "berceuse", "barcarolle", "humoresque")) {
            return "独奏与组曲";
        }
        if (containsAny(s, "芭蕾", "舞曲", "管弦乐", "小夜曲", "嬉游曲", "进行曲", "间奏曲", "音诗", "田园", "随想曲",
                "船歌", "摇篮曲", "哀歌", "悲歌", "浪漫曲", "大海", "图画展览会", "波莱罗", "达芙妮", "春之祭",
                "火鸟", "彼得鲁什卡", "天鹅湖", "胡桃夹子", "睡美人", "水上音乐", "焰火", "动物狂欢节", "行星",
                "四季", "查拉图斯特拉", "蒂尔", "英雄生涯", "水仙女", "游戏",
                "ballet", "dance", "orchestr", "serenade", "divertimento", "march", "intermezzo", "capriccio",
                "elegy", "romance", "bolero", "firebird", "rite of spring", "pictures at an exhibition",
                "carnival of the animals", "water music", "planets", "four seasons")) {
            return "管弦与芭蕾";
        }
        return "";
    }

    static boolean isHiResWork(WorkEntry work) {
        if (work == null || work.performances == null) return false;
        for (PerformanceEntry p : work.performances) {
            if (p == null || p.tracks == null) continue;
            for (TidalClient.Track t : p.tracks) {
                if (t == null || t.payload == null) continue;
                int bit = t.payload.optInt("bitDepth", t.payload.optInt("bit_depth", 0));
                int sr = t.payload.optInt("sampleRate", t.payload.optInt("sample_rate", 0));
                if (bit >= 24 || sr >= 88200) return true;
                String fmt = t.payload.optString("audioFormat", t.payload.optString("audio_format", "")).toLowerCase(Locale.ROOT);
                if (fmt.equals("dsf") || fmt.equals("dff") || fmt.contains("dsd")) return true;
                String badge = t.payload.optString("audioBadge", t.payload.optString("audio_badge", "")).toLowerCase(Locale.ROOT);
                if (badge.contains("hi-res") || badge.contains("dsd") || badge.contains("24bit")) return true;
            }
        }
        return false;
    }

    static ComposerProfile composerProfile(String key, String displayName) {
        String safeName = displayName == null ? "" : displayName.trim();
        String primary = safeName;
        String secondary = "";
        int sep = safeName.indexOf(" · ");
        if (sep > 0) {
            primary = safeName.substring(0, sep).trim();
            secondary = safeName.substring(sep + 3).trim();
        }
        String[] meta = key == null ? null : COMPOSER_META.get(key);
        String era = meta != null ? meta[0] : "";
        String years = meta != null ? meta[1] : "";
        return new ComposerProfile(key, primary, secondary, era, years);
    }

    static String extractCatalogueCode(String title) {
        if (title == null || title.isEmpty()) return "";
        Matcher m = CATALOGUE_CODE.matcher(title);
        if (!m.find()) return "";
        String raw = SPACES.matcher(m.group(1).trim()).replaceAll(" ");
        // Normalize common prefixes for crisp typographic display (e.g. "bwv988" -> "BWV 988", "op.67" -> "Op. 67")
        raw = raw.replaceFirst("(?i)^bwv\\s*", "BWV ");
        raw = raw.replaceFirst("(?i)^hwv\\s*", "HWV ");
        raw = raw.replaceFirst("(?i)^rv\\s*", "RV ");
        raw = raw.replaceFirst("(?i)^woo\\s*", "WoO ");
        raw = raw.replaceFirst("(?i)^kv?\\.?\\s*", "K. ");
        raw = raw.replaceFirst("(?i)^op\\.?\\s*", "Op. ");
        raw = raw.replaceFirst("(?i)^hob\\.?\\s*", "Hob. ");
        raw = raw.replaceFirst("(?i)^d\\.?\\s*", "D. ");
        raw = raw.replaceFirst("(?i)^s\\.?\\s*", "S. ");
        return raw.trim();
    }

    private static final String[] ROMANS = {
            "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X",
            "XI", "XII", "XIII", "XIV", "XV", "XVI", "XVII", "XVIII", "XIX", "XX",
            "XXI", "XXII", "XXIII", "XXIV", "XXV", "XXVI", "XXVII", "XXVIII", "XXIX", "XXX"
    };

    static String romanMovement(int index) {
        if (index >= 1 && index <= ROMANS.length) return ROMANS[index - 1];
        return String.format(Locale.ROOT, "%02d", Math.max(0, index));
    }

    static String durationRangeLabel(List<PerformanceEntry> performances) {
        if (performances == null || performances.isEmpty()) return "";
        long minSec = Long.MAX_VALUE;
        long maxSec = 0;
        for (PerformanceEntry p : performances) {
            if (p != null && p.totalDurationSeconds >= 60) {
                minSec = Math.min(minSec, p.totalDurationSeconds);
                maxSec = Math.max(maxSec, p.totalDurationSeconds);
            }
        }
        if (maxSec <= 0 || minSec == Long.MAX_VALUE) return "";
        long minMin = Math.max(1, Math.round(minSec / 60.0));
        long maxMin = Math.max(1, Math.round(maxSec / 60.0));
        if (minMin == maxMin) return minMin + " 分钟";
        return minMin + "–" + maxMin + " 分钟";
    }

    static String shortPerformerLabel(PerformanceEntry perf, int index) {
        if (perf == null) return "版本 " + index;
        String base = perf.performerLine != null && !perf.performerLine.trim().isEmpty()
                ? perf.performerLine.trim()
                : (perf.album != null ? perf.album.trim() : "");
        if (base.contains(" / ")) base = base.substring(0, base.indexOf(" / ")).trim();
        if (base.contains(" · ")) base = base.substring(0, base.indexOf(" · ")).trim();
        if (base.length() > 18) base = base.substring(0, 17).trim() + "…";
        String year = perf.year != null ? perf.year.trim() : "";
        if (!year.isEmpty() && !base.isEmpty()) return year + " · " + base;
        if (!base.isEmpty()) return base;
        if (!year.isEmpty()) return "标签年份 " + year;
        return "版本 " + index;
    }
}
