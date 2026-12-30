package com.tidalgui.player;

import com.tidalgui.player.LocalLibrary.LocalGroup;
import com.tidalgui.player.TidalClient.Track;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Query-local search. The selected mirror owns the index, its revision and its pinyin aliases. */
final class SmartSearch {
    private SmartSearch() {}

    static final class Result {
        final List<Track> tracks;
        final List<LocalGroup> albums, artists;
        final List<String> playlists;
        final boolean structured;

        private Result(List<Track> tracks, List<LocalGroup> albums, List<LocalGroup> artists,
                       List<String> playlists, boolean structured) {
            this.tracks = tracks;
            this.albums = albums;
            this.artists = artists;
            this.playlists = playlists;
            this.structured = structured;
        }
    }

    static boolean structured(String query) {
        return new Query(query).structured;
    }

    static String keywords(String query) {
        return new Query(query).indexText;
    }

    /** Reapply a drill-down to a fresh, mutable album/artist list, preserving its playback order. */
    static void filter(List<Track> tracks, String query) {
        Query parsed = new Query(query);
        if (parsed.structured) tracks.removeIf(track -> !parsed.accepts(track));
    }

    static Result search(LocalLibrary library, String query) {
        return finish(library, query, prepare(library, query, null));
    }

    static List<Track> songs(LocalLibrary library, String query) {
        return songs(library, query, null);
    }

    static List<Track> songs(LocalLibrary library, String query, Consumer<List<Track>> orderTies) {
        return prepare(library, query, orderTies).tracks;
    }

    // Display one song per version group, but retain every matching album and
    // credit for the other tabs. Both lists share a single index/filter pass.
    static final class Prepared {
        final List<Track> tracks;
        private final List<Track> matches;

        private Prepared(List<Track> matches, CloudVersionSearch versions) {
            this.matches = matches;
            tracks = versions == null ? matches : versions.representatives(matches);
        }
    }

    static Prepared prepare(LocalLibrary library, String query, Consumer<List<Track>> orderTies) {
        Query parsed = new Query(query);
        CloudVersionSearch versions = library.versionSearch();
        // Older mirrors don't index every credit, and the server's combined pinyin
        // excludes composers and original names. Never prune a scoped match using it.
        List<Track> candidates = parsed.structured || parsed.indexText.isEmpty()
                ? library.popularView() : library.searchPopular(parsed.indexText);
        return parsed.prepare(candidates, orderTies, versions);
    }

    static Result finish(LocalLibrary library, String query, List<Track> songs) {
        return finish(library, query, new Prepared(songs, null));
    }

    @androidx.annotation.OptIn(markerClass = androidx.media3.common.util.UnstableApi.class)
    static Result finish(LocalLibrary library, String query, Prepared prepared) {
        List<Track> songs = prepared.tracks;
        if (structured(query)) {
            // Never expose the other tracks of a matching album, artist or unrelated playlist.
            List<LocalGroup> albums = Thread.currentThread().isInterrupted()
                    ? Collections.emptyList() : LocalLibraryScreens.groupTracks(prepared.matches, 1);
            List<LocalGroup> artists = Thread.currentThread().isInterrupted()
                    ? Collections.emptyList() : LocalLibraryScreens.groupTracks(prepared.matches, 3);
            return new Result(songs, albums, artists, Collections.emptyList(), true);
        }
        String term = LocalLibrary.normalizeSearchText(query).trim();
        List<LocalGroup> albums = ranked(library.searchPopularGroups(1, term), g -> match(g.label, term));
        List<LocalGroup> artists = ranked(library.searchPopularGroups(3, term), g -> match(g.label, term));
        String[] words = term.split("\\s+");
        List<String> playlists = ranked(library.playlists(), name -> {
            String key = LocalLibrary.searchLabel(name);
            for (String word : words) if (!key.contains(word)) return -1;
            return match(name, term);
        });
        return new Result(songs, albums, artists, playlists, false);
    }

    // Compute the rank only once per candidate. Only equally relevant songs follow the user's library sort.
    private static <T> List<T> ranked(List<T> candidates, ToIntFunction<T> rank) {
        return ranked(candidates, rank, null);
    }

    private static <T> List<T> ranked(List<T> candidates, ToIntFunction<T> rank, Consumer<List<T>> orderTies) {
        List<List<T>> buckets = new ArrayList<>();
        for (T item : candidates) {
            if (Thread.currentThread().isInterrupted()) return new ArrayList<>();
            int index = rank.applyAsInt(item);
            if (index < 0) continue;
            while (index >= buckets.size()) buckets.add(new ArrayList<>());
            buckets.get(index).add(item);
        }
        if (orderTies != null) {
            for (List<T> bucket : buckets) {
                if (Thread.currentThread().isInterrupted()) return new ArrayList<>();
                if (bucket.size() > 1) orderTies.accept(bucket);
            }
        }
        if (buckets.size() == 1) return buckets.get(0);
        List<T> results = new ArrayList<>();
        for (List<T> bucket : buckets) results.addAll(bucket);
        return results;
    }

    private static int match(String label, String term) {
        if (label.isEmpty()) return 3;
        String text = LocalLibrary.normalizeSearchText(label);
        if (text.equals(term)) return 0;
        if (text.startsWith(term)) return 1;
        return text.contains(term) ? 2 : 3;
    }

    private static int relevance(Track track, String term, boolean cloud) {
        if (term.isEmpty()) return 0;
        int title = match(track.title, term);
        if (title < 2) return title;
        // The server ranks a current title substring above every alias-only
        // hit. Keep the phone's existing order within each title tier.
        int base = cloud && title == 3 ? 5 : 2;
        int original = match(track.rawOrigTitle(), term);
        if (original < 2) return base + original;
        if (title == 2 || original == 2) return base + 2;
        int artist = Math.min(match(track.artist, term), match(track.rawOrigArtist(), term));
        artist = Math.min(artist, match(track.payload.optString("album_artist"), term));
        if (artist < 3) return base + 3 + artist;
        return base + 6 + Math.min(match(track.album, term), match(track.rawOrigAlbum(), term));
    }

    private enum Field {
        TEXT, TITLE, ARTIST, ALBUM, GENRE, YEAR, FORMAT, QUALITY, COUNTRY, COMPOSER;

        static Field parse(String key) {
            if (key == null) return TEXT;
            switch (key) {
                case "歌名": case "曲名": case "标题": case "歌曲": case "title": case "song": return TITLE;
                case "艺人": case "歌手": case "artist": return ARTIST;
                case "专辑": case "album": return ALBUM;
                case "流派": case "风格": case "genre": return GENRE;
                case "年份": case "年": case "year": return YEAR;
                case "格式": case "编码": case "format": case "codec": return FORMAT;
                case "音质": case "quality": return QUALITY;
                case "国家": case "地区": case "country": return COUNTRY;
                case "作曲": case "作曲家": case "composer": return COMPOSER;
                default: return TEXT;
            }
        }
    }

    // Quoted text stays in one field. A colon in ordinary text (e.g. Bach: Sonata) is literal.
    private static final Pattern TOKEN = Pattern.compile(
            "(?:([\\p{L}]+)\\s*[:：]\\s*)?(?:\"([^\"]*)\"|“([^”]*)”|'([^']*)'|(\\S+)|$)");
    private static final Pattern RANGE = Pattern.compile("([0-9]{4})(?:\\s*[-–—~至]\\s*([0-9]{4}))?");
    private static final Pattern YEAR = Pattern.compile("(?<![0-9])[0-9]{4}(?![0-9])");

    static final class Query {
        final String indexText;
        private final boolean structured;
        private final List<Filter> filters = new ArrayList<>();
        private final List<String> words = new ArrayList<>();
        private final String term;

        Query(String query) {
            String text = LocalLibrary.normalizeSearchText(query).trim();
            StringBuilder indexed = new StringBuilder(), free = new StringBuilder();
            Matcher tokens = TOKEN.matcher(text);
            String title = "";
            boolean hasQuote = false;
            while (tokens.find()) {
                if (tokens.start() == tokens.end()) continue;
                Field field = Field.parse(tokens.group(1));
                boolean quoted = tokens.group(2) != null || tokens.group(3) != null || tokens.group(4) != null;
                String value = "";
                for (int i = 2; i <= 5; i++) if (tokens.group(i) != null) value = tokens.group(i).trim();
                if (field == Field.TEXT && tokens.group(1) != null) {
                    value = tokens.group();
                    quoted = false;
                }
                if (field == Field.TEXT) {
                    free.append(' ').append(value);
                    words.add(value);
                    hasQuote |= quoted;
                } else filters.add(new Filter(field, value));
                if (field == Field.TITLE) title = value;
                // Only text (without field names, codecs and ranges) can transfer
                // to a simple keyword search in the classical library.
                if (field != Field.FORMAT && field != Field.QUALITY && field != Field.YEAR) {
                    indexed.append(' ').append(value);
                }
            }
            structured = hasQuote || !filters.isEmpty();
            indexText = indexed.toString().trim();
            term = title.isEmpty() ? free.toString().trim() : title;
        }

        List<Track> select(List<Track> candidates) {
            return select(candidates, null);
        }

        List<Track> select(List<Track> candidates, Consumer<List<Track>> orderTies) {
            return prepare(candidates, orderTies, null).tracks;
        }

        Prepared prepare(List<Track> candidates, Consumer<List<Track>> orderTies, CloudVersionSearch versions) {
            boolean cloud = versions != null && (structured || !indexText.isEmpty());
            Consumer<List<Track>> sort = !cloud ? orderTies : ties -> {
                if (orderTies != null) orderTies.accept(ties);
                versions.orderByWeight(ties);
            };
            List<Track> matches = ranked(candidates, track -> accepts(track) ? relevance(track, term, cloud) : -1, sort);
            return new Prepared(matches, cloud ? versions : null);
        }

        private boolean accepts(Track track) {
            if (!structured) return true; // Ordinary words have already gone through searchPopular.
            AudioSpec spec = null;
            for (Filter filter : filters) {
                if (spec == null && (filter.field == Field.FORMAT || filter.field == Field.QUALITY)) {
                    spec = AudioSpec.catalogue(track);
                }
                if (!filter.accepts(track, spec)) return false;
            }
            if (!words.isEmpty()) {
                String key = LocalLibrary.mobileSearchKey(track, false);
                boolean expanded = false;
                for (String word : words) {
                    if (word.isEmpty()) return false;
                    if (key.contains(word)) continue;
                    if (expanded || SearchPinyin.hasHan(word)) return false;
                    key = SearchPinyin.expand(key);
                    if (!key.contains(word)) return false;
                    expanded = true;
                }
            }
            return true;
        }
    }

    private static final class Filter {
        final Field field;
        final String value;
        private final Map<String, Boolean> labels = new HashMap<>();
        private int from, to;

        Filter(Field field, String value) {
            this.field = field;
            this.value = value;
            if (field == Field.YEAR) {
                Matcher years = RANGE.matcher(value);
                if (years.matches()) {
                    from = Integer.parseInt(years.group(1));
                    to = years.group(2) == null ? from : Integer.parseInt(years.group(2));
                }
            }
        }

        private boolean contains(String label) {
            if (label.isEmpty()) return false;
            if (label.contains(value)) return true;
            Boolean cached = labels.get(label);
            if (cached != null) return cached;
            if (SearchPinyin.hasHan(value) && !SearchPinyin.hasHan(label)) return false;
            String normalized = LocalLibrary.normalizeSearchText(label);
            boolean match = normalized.contains(value) || (!SearchPinyin.hasHan(value)
                    && SearchPinyin.expand(normalized).contains(value));
            if (labels.size() < 4096) labels.put(label, match);
            return match;
        }

        boolean accepts(Track track, AudioSpec spec) {
            if (value.isEmpty()) return false;
            switch (field) {
                case TITLE: return contains(track.title) || contains(track.rawOrigTitle()) || suppliedAlias(track);
                case ARTIST: return contains(track.artist) || contains(track.rawOrigArtist())
                        || contains(track.payload.optString("album_artist"))
                        || contains(track.payload.optString("orig_album_artist")) || suppliedAlias(track);
                case ALBUM: return contains(track.album) || contains(track.rawOrigAlbum()) || suppliedAlias(track);
                case GENRE: return contains(LocalLibrary.trackGenre(track));
                case COUNTRY: return contains(LocalLibrary.trackCountry(track));
                case COMPOSER: return contains(track.payload.optString("composer"));
                case YEAR:
                    if (from == 0 || from > to) return false;
                    Matcher m = YEAR.matcher(track.payload.optString("year"));
                    if (!m.find()) return false;
                    int year = Integer.parseInt(m.group());
                    return from <= year && year <= to;
                case FORMAT: return spec.format.equalsIgnoreCase(value);
                case QUALITY:
                    switch (value) {
                        case "hi-res": case "hires": case "hi_res": case "高清": return spec.highlighted;
                        case "无损": case "lossless":
                            return spec.highlighted || AudioSpec.isLosslessCodec(spec.format)
                                    || "WAV".equals(spec.format) || "AIFF".equals(spec.format)
                                    || "无损".equals(spec.badge) || track.payload.optBoolean("lossless");
                        default: return spec.badge.equalsIgnoreCase(value);
                    }
                default: return false;
            }
        }

        // Pre-Android 10 devices lack ICU pinyin. The server emits aliases in
        // title, artist, album, album-artist order. Only use unambiguous boundaries.
        private boolean suppliedAlias(Track track) {
            String aliases = track.payload.optString("pinyin");
            if (aliases.isEmpty() || !aliases.contains(value)) return false;
            String[] names = {track.title, track.artist, track.album, track.payload.optString("album_artist")};
            int count = 0, single = -1;
            for (int i = 0; i < names.length; i++) {
                if (SearchPinyin.hasHan(names[i])) {
                    count++;
                    single = i;
                }
            }
            if (count == 0) return false;
            if (count == 1) return ownsAlias(single);
            String[] parts = aliases.split("\\s+");
            if (parts.length != count * 2) return false;
            int pos = 0;
            boolean found = false;
            for (int i = 0; i < names.length; i++) {
                if (!SearchPinyin.hasHan(names[i])) continue;
                // Mixed names and punctuation can emit extra joined tokens.
                if (parts[pos + 1].length() != names[i].length()) return false;
                if (ownsAlias(i) && (parts[pos].contains(value) || parts[pos + 1].contains(value))) found = true;
                pos += 2;
            }
            return found;
        }

        private boolean ownsAlias(int index) {
            return field == Field.TITLE ? index == 0 : field == Field.ALBUM ? index == 2 : index == 1 || index == 3;
        }
    }
}
