package com.tidalgui.player;

import java.text.Normalizer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Display hints only. Never used to choose files, skip downloads or build relay hashes. */
final class LocalPresence {
    private static final Pattern EDITION = Pattern.compile(
            "(?i)\\s*(?:[(\\[【–—-])\\s*(?:\\d{4}\\s+)?(?:re-?master(?:ed)?|deluxe|expanded|anniversary|special edition|hi-?res|lossless|无损|豪华版|重制版|纪念版|高清版|\\d+\\s*bit|dsd\\d+)(?:[ /.,-]*(?:edition|version|\\d{2,4}(?:\\.\\d+)?(?:khz)?|版))*[)\\]】]?\\s*$");
    private static final Pattern SEPARATOR = Pattern.compile("(?i)\\s+·\\s+|\\s+(?:feat\\.?|ft\\.?|with)\\s+|[,，、;；]");
    private static final Pattern IGNORE = Pattern.compile("[^\\p{L}\\p{N}]+");
    private final Map<String, Map<String, Set<Long>>> songs = new HashMap<>();
    private final Map<String, Set<String>> albums = new HashMap<>();

    static String key(String raw) {
        if (raw == null) return "";
        String text = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        text = EDITION.matcher(text).replaceFirst("");
        return IGNORE.matcher(Normalizer.normalize(text, Normalizer.Form.NFKD)).replaceAll("");
    }

    static String credit(String raw) {
        return raw == null ? "" : key(SEPARATOR.split(raw, 2)[0]);
    }

    void add(String title, String artist, String album, String albumArtist, long seconds) {
        String song = key(title), by = credit(artist);
        if (song.isEmpty() || by.isEmpty()) return;
        songs.computeIfAbsent(by, k -> new HashMap<>()).computeIfAbsent(song, k -> new HashSet<>()).add(seconds);
        String release = key(album);
        if (release.isEmpty()) return;
        String band = credit(albumArtist);
        albums.computeIfAbsent(release + "|" + (band.isEmpty() ? by : band), k -> new HashSet<>()).add(song + "|" + by);
    }

    int count(String album, String artist) {
        Set<String> tracks = albums.get(key(album) + "|" + credit(artist));
        return tracks == null ? 0 : tracks.size();
    }

    private static boolean closeLength(Set<Long> copies, long seconds) {
        for (long n : copies) if (n <= 0 || seconds <= 0 || Math.abs(seconds - n) <= 3) return true;
        return false;
    }

    private static boolean near(String a, String b) {
        if (Math.min(a.length(), b.length()) < 8 || Math.abs(a.length() - b.length()) > 1) return false;
        if (a.length() > b.length()) return near(b, a);
        int i = 0;
        while (i < a.length() && a.charAt(i) == b.charAt(i)) i++;
        if (i == b.length() || Character.isDigit(b.charAt(i)) ||
                (i < a.length() && Character.isDigit(a.charAt(i)))) return false;
        return a.substring(i + (a.length() == b.length() ? 1 : 0)).equals(b.substring(i + 1));
    }

    String hint(String title, String artist, long seconds) {
        Map<String, Set<Long>> releases = songs.get(credit(artist));
        if (releases == null) return null;
        String song = key(title);
        Set<Long> exact = releases.get(song);
        if (exact != null) return closeLength(exact, seconds) ? "本地已有" : null;
        if (song.length() >= 8) for (Map.Entry<String, Set<Long>> e : releases.entrySet()) {
            if (near(song, e.getKey()) && closeLength(e.getValue(), seconds)) return "疑似已有";
        }
        return null;
    }
}
