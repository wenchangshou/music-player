package com.tidalgui.player;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * The local library seen four more ways, all offline and pure computation (testable on the JVM):
 * by folder, its duplicate copies, smart playlists and listening statistics from the listening log.
 */
final class LibraryInsights {
    private LibraryInsights() {}

    // ───────────── folders ─────────────

    /** Folders of files that are in none of the scanned folders (picked one by one). */
    static final String OTHER = "\u0001other";

    /** The folder of a document id such as "primary:Music/Album/01.flac": "primary:Music/Album". */
    static String parentOf(String documentId) {
        if (documentId == null || documentId.isEmpty()) return "";
        int slash = documentId.lastIndexOf('/');
        if (slash >= 0) return documentId.substring(0, slash);
        int colon = documentId.indexOf(':');
        return colon >= 0 ? documentId.substring(0, colon + 1) : "";
    }

    /** The last part of a folder path, for display: "primary:Music/Album" → "Album", "primary:" → "存储根目录". */
    static String folderName(String path) {
        if (OTHER.equals(path)) return "单独导入的文件";
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path.substring(path.indexOf(':') + 1);
        return name.isEmpty() ? "存储根目录" : name;
    }

    static final class Folder {
        final String path;
        final String name;
        int songs;
        /** A song in it, for a cover. */
        TidalClient.Track sample;

        Folder(String path) {
            this.path = path;
            this.name = folderName(path);
        }
    }

    static final class FolderView {
        final List<Folder> folders = new ArrayList<>();
        final List<TidalClient.Track> tracks = new ArrayList<>();
    }

    static boolean within(String folder, String path) {
        if (folder.equals(path)) return true;
        String prefix = path.endsWith(":") || path.endsWith("/") ? path : path + "/";
        return folder.startsWith(prefix);
    }

    /**
     * One level of the folder tree. {@code path} null: the scanned folders ({@code roots}) and, for
     * files outside them, {@link #OTHER}. Otherwise the subfolders of {@code path} and its own songs.
     * {@code folders} gives each track's folder (see {@link #parentOf}).
     */
    static FolderView browse(List<TidalClient.Track> tracks, Map<Long, String> folders, List<String> roots, String path) {
        FolderView view = new FolderView();
        Map<String, Folder> found = new LinkedHashMap<>();
        if (path == null) {
            for (String root : roots) if (!found.containsKey(root)) found.put(root, new Folder(root));
            for (TidalClient.Track track : tracks) {
                String folder = folders.get(track.id);
                String root = null;
                for (String candidate : roots) {
                    if (folder != null && within(folder, candidate) && (root == null || candidate.length() > root.length())) {
                        root = candidate;
                    }
                }
                if (root == null) root = OTHER;
                Folder entry = found.get(root);
                if (entry == null) found.put(root, entry = new Folder(root));
                count(entry, track);
            }
            for (Folder folder : found.values()) if (folder.songs > 0) view.folders.add(folder);
            return view;
        }
        for (TidalClient.Track track : tracks) {
            String folder = folders.get(track.id);
            if (OTHER.equals(path)) {
                boolean inRoot = false;
                for (String root : roots) inRoot |= folder != null && within(folder, root);
                if (!inRoot) view.tracks.add(track);
                continue;
            }
            if (folder == null || !within(folder, path)) continue;
            if (folder.equals(path)) {
                view.tracks.add(track);
                continue;
            }
            String prefix = path.endsWith(":") || path.endsWith("/") ? path : path + "/";
            int end = folder.indexOf('/', prefix.length());
            String child = end < 0 ? folder : folder.substring(0, end);
            Folder entry = found.get(child);
            if (entry == null) found.put(child, entry = new Folder(child));
            count(entry, track);
        }
        view.folders.addAll(found.values());
        java.text.Collator collator = java.text.Collator.getInstance();
        Collections.sort(view.folders, (a, b) -> collator.compare(a.name, b.name));
        return view;
    }

    private static void count(Folder folder, TidalClient.Track track) {
        folder.songs++;
        if (folder.sample == null) folder.sample = track;
    }

    /** The folder above {@code path} within its scanned folder, or null at a scanned folder (or OTHER). */
    static String up(String path, List<String> roots) {
        if (path == null || OTHER.equals(path) || roots.contains(path)) return null;
        String parent = parentOf(path);
        for (String root : roots) if (within(parent, root)) return parent;
        return null;
    }

    // ───────────── duplicates ─────────────

    /** Songs whose lengths differ by more than this are different recordings. */
    static final long SAME_LENGTH_SECONDS = 3;

    /**
     * Copies of the same song: same title and first artist (traditional read as simplified), and
     * lengths within {@link #SAME_LENGTH_SECONDS} when both are known. Each group is best copy first.
     */
    static List<List<TidalClient.Track>> duplicates(List<TidalClient.Track> tracks) {
        Map<String, List<TidalClient.Track>> byName = new LinkedHashMap<>();
        for (TidalClient.Track track : tracks) {
            String key = songKey(track);
            if (key == null) continue;
            List<TidalClient.Track> list = byName.get(key);
            if (list == null) byName.put(key, list = new ArrayList<>());
            list.add(track);
        }
        List<List<TidalClient.Track>> groups = new ArrayList<>();
        for (List<TidalClient.Track> same : byName.values()) {
            if (same.size() < 2) continue;
            List<TidalClient.Track> left = new ArrayList<>(same);
            Collections.sort(left, LibraryInsights::better);
            while (left.size() > 1) {
                TidalClient.Track first = left.remove(0);
                List<TidalClient.Track> group = new ArrayList<>();
                group.add(first);
                for (int i = 0; i < left.size(); i++) {
                    if (sameLength(first, left.get(i))) group.add(left.remove(i--));
                }
                if (group.size() > 1) groups.add(group);
            }
        }
        return groups;
    }

    static String songKey(TidalClient.Track track) {
        String key = DownloadTasks.nameKey(track.title, track.artist);
        return key == null ? null : LyricsFill.simplified(key);
    }

    static boolean sameLength(TidalClient.Track a, TidalClient.Track b) {
        long x = a.payload.optLong("duration"), y = b.payload.optLong("duration");
        return x <= 0 || y <= 0 || Math.abs(x - y) <= SAME_LENGTH_SECONDS;
    }

    /** Lossless before lossy, then the larger file (higher bitrate or resolution). */
    static int better(TidalClient.Track a, TidalClient.Track b) {
        int lossless = Boolean.compare(b.payload.optBoolean("lossless"), a.payload.optBoolean("lossless"));
        if (lossless != 0) return lossless;
        return Long.compare(b.payload.optLong("scan_size"), a.payload.optLong("scan_size"));
    }

    // ───────────── smart playlists ─────────────

    enum Smart {
        RECENT("最近添加", "按文件时间，最新的 100 首"),
        MOST("最常听", "近 90 天播放最多的 100 首"),
        FORGOTTEN("很久没听", "听过、但 60 天没再听的歌"),
        UNPLAYED("从没听过", "曲库里还没播放过的歌"),
        HIRES("Hi-Res / DSD", "24-bit / 88.2kHz+ 与 DSD 高解析母带"),
        LOSSLESS("无损", "FLAC、WAV 等无损文件");

        final String title;
        final String about;

        Smart(String title, String about) {
            this.title = title;
            this.about = about;
        }
    }

    static final int SMART_LIMIT = 100;

    /** The songs of a smart playlist, from the library and the listening log. */
    static List<TidalClient.Track> smart(Smart kind, List<TidalClient.Track> library, List<ListeningLog.Entry> log, long now) {
        List<TidalClient.Track> result = new ArrayList<>();
        switch (kind) {
            case RECENT: {
                result.addAll(library);
                Collections.sort(result, (a, b) -> Long.compare(b.payload.optLong("scan_modified"), a.payload.optLong("scan_modified")));
                break;
            }
            case MOST: {
                Map<Long, Integer> plays = plays(log, now - 90 * 86_400_000L);
                for (TidalClient.Track track : library) if (plays.containsKey(track.id)) result.add(track);
                Collections.sort(result, (a, b) -> Integer.compare(plays.get(b.id), plays.get(a.id)));
                break;
            }
            case FORGOTTEN: {
                Map<Long, Long> last = lastPlayed(log);
                long cutoff = now - 60 * 86_400_000L;
                for (TidalClient.Track track : library) {
                    Long at = last.get(track.id);
                    if (at != null && at < cutoff) result.add(track);
                }
                Collections.sort(result, (a, b) -> Long.compare(last.get(a.id), last.get(b.id)));
                break;
            }
            case UNPLAYED: {
                Set<Long> heard = new HashSet<>();
                for (ListeningLog.Entry entry : log) heard.add(entry.id);
                for (TidalClient.Track track : library) if (!heard.contains(track.id)) result.add(track);
                Collections.sort(result, (a, b) -> Long.compare(b.payload.optLong("scan_modified"), a.payload.optLong("scan_modified")));
                break;
            }
            case HIRES: {
                for (TidalClient.Track track : library) {
                    int sr = track.payload.optInt("sampleRate", 0);
                    int bd = track.payload.optInt("bitDepth", 0);
                    String codec = track.payload.optString("codec", "").toUpperCase(java.util.Locale.ROOT);
                    if (codec.contains("DSD") || codec.equals("DSF") || codec.equals("DFF") || sr > 48000 || bd >= 24) {
                        result.add(track);
                    }
                }
                Collections.sort(result, (a, b) -> Integer.compare(
                        b.payload.optInt("sampleRate", 0) + b.payload.optInt("bitDepth", 0) * 1000,
                        a.payload.optInt("sampleRate", 0) + a.payload.optInt("bitDepth", 0) * 1000));
                break;
            }
            default:
                for (TidalClient.Track track : library) if (track.payload.optBoolean("lossless")) result.add(track);
                java.text.Collator collator = java.text.Collator.getInstance();
                Collections.sort(result, (a, b) -> {
                    int album = collator.compare(a.album, b.album);
                    if (album != 0) return album;
                    int disc = Integer.compare(number(a, "disc_number", 1),
                            number(b, "disc_number", 1));
                    if (disc != 0) return disc;
                    return Integer.compare(number(a, "track_number", Integer.MAX_VALUE),
                            number(b, "track_number", Integer.MAX_VALUE));
                });
                return result;
        }
        return result.size() > SMART_LIMIT ? new ArrayList<>(result.subList(0, SMART_LIMIT)) : result;
    }

    /** A disc or track number tag such as "3/12"; {@code fallback} when missing. */
    static int number(TidalClient.Track track, String field, int fallback) {
        String value = track.payload.optString(field).split("/", 2)[0].trim();
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException absent) {
            return fallback;
        }
    }

    /** Real plays (not skips) of each song since {@code since}. */
    static Map<Long, Integer> plays(List<ListeningLog.Entry> log, long since) {
        Map<Long, Integer> plays = new HashMap<>();
        for (ListeningLog.Entry entry : log) {
            if (entry.at < since || entry.skipped) continue;
            Integer count = plays.get(entry.id);
            plays.put(entry.id, count == null ? 1 : count + 1);
        }
        return plays;
    }

    static Map<Long, Long> lastPlayed(List<ListeningLog.Entry> log) {
        Map<Long, Long> last = new HashMap<>();
        for (ListeningLog.Entry entry : log) {
            if (entry.skipped) continue;
            Long at = last.get(entry.id);
            if (at == null || entry.at > at) last.put(entry.id, entry.at);
        }
        return last;
    }

    // ───────────── listening statistics ─────────────

    enum Period {
        WEEK("本周"), MONTH("本月"), YEAR("今年"), ALL("全部");

        final String label;

        Period(String label) { this.label = label; }
    }

    /** Start of the calendar week (Monday), month or year containing {@code now}; 0 for all. */
    static long periodStart(Period period, long now, TimeZone zone) {
        if (period == Period.ALL) return 0;
        Calendar calendar = Calendar.getInstance(zone);
        calendar.setTimeInMillis(now);
        calendar.set(Calendar.HOUR_OF_DAY, 0);
        calendar.set(Calendar.MINUTE, 0);
        calendar.set(Calendar.SECOND, 0);
        calendar.set(Calendar.MILLISECOND, 0);
        if (period == Period.WEEK) {
            int back = (calendar.get(Calendar.DAY_OF_WEEK) + 5) % 7; // Monday → 0
            calendar.add(Calendar.DAY_OF_MONTH, -back);
        } else if (period == Period.MONTH) {
            calendar.set(Calendar.DAY_OF_MONTH, 1);
        } else {
            calendar.set(Calendar.DAY_OF_YEAR, 1);
        }
        return calendar.getTimeInMillis();
    }

    /** A song, album or artist with the minutes and plays it got. */
    static final class Ranked {
        final String name;
        final String detail;
        double minutes;
        int plays;
        long id;

        Ranked(String name, String detail) {
            this.name = name;
            this.detail = detail;
        }
    }

    static final class Stats {
        long seconds;
        int plays;
        int songs;
        int days;
        /** Minutes per hour of the day, 0–23. */
        final double[] hours = new double[24];
        final List<Ranked> topSongs = new ArrayList<>();
        final List<Ranked> topAlbums = new ArrayList<>();
        final List<Ranked> topArtists = new ArrayList<>();
        /** The hour with the most listening, or -1 with none. */
        int peakHour = -1;
    }

    static final int TOP = 10;

    static Stats stats(List<ListeningLog.Entry> log, long since, long now, TimeZone zone) {
        Stats stats = new Stats();
        Map<String, Ranked> songs = new HashMap<>(), albums = new HashMap<>(), artists = new HashMap<>();
        Set<Long> distinct = new HashSet<>();
        Set<Integer> days = new HashSet<>();
        Calendar calendar = Calendar.getInstance(zone);
        for (ListeningLog.Entry entry : log) {
            if (entry.at < since || entry.at > now || entry.played <= 0) continue;
            double minutes = entry.played / 60.0;
            stats.seconds += entry.played;
            calendar.setTimeInMillis(entry.at);
            stats.hours[calendar.get(Calendar.HOUR_OF_DAY)] += minutes;
            days.add(calendar.get(Calendar.YEAR) * 1000 + calendar.get(Calendar.DAY_OF_YEAR));
            boolean play = !entry.skipped;
            if (play) {
                stats.plays++;
                distinct.add(entry.id);
            }
            String artist = entry.artist.isEmpty() ? "未知艺人" : entry.artist;
            add(songs, entry.id + "", entry.title, artist, minutes, play).id = entry.id;
            if (!entry.album.isEmpty()) {
                String by = entry.albumArtist.isEmpty() ? artist : entry.albumArtist;
                add(albums, entry.albumKey(), entry.album, by, minutes, play);
            }
            for (String name : LocalLibrary.splitArtists(artist)) {
                add(artists, LocalLibrary.nameKey(name), name, "", minutes, play);
            }
        }
        stats.songs = distinct.size();
        stats.days = days.size();
        double peak = 0;
        for (int hour = 0; hour < 24; hour++) {
            if (stats.hours[hour] > peak) {
                peak = stats.hours[hour];
                stats.peakHour = hour;
            }
        }
        top(songs, stats.topSongs);
        top(albums, stats.topAlbums);
        top(artists, stats.topArtists);
        return stats;
    }

    private static Ranked add(Map<String, Ranked> map, String key, String name, String detail, double minutes, boolean play) {
        Ranked ranked = map.get(key);
        if (ranked == null) map.put(key, ranked = new Ranked(name, detail));
        ranked.minutes += minutes;
        if (play) ranked.plays++;
        return ranked;
    }

    private static void top(Map<String, Ranked> map, List<Ranked> into) {
        List<Ranked> all = new ArrayList<>(map.values());
        Collections.sort(all, (a, b) -> {
            int plays = Integer.compare(b.plays, a.plays);
            return plays != 0 ? plays : Double.compare(b.minutes, a.minutes);
        });
        for (Ranked ranked : all) {
            if (into.size() >= TOP) break;
            if (ranked.plays > 0) into.add(ranked);
        }
    }

    /** "12 小时 5 分钟", "38 分钟". */
    static String hoursText(long seconds) {
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + " 分钟";
        return minutes / 60 + " 小时" + (minutes % 60 == 0 ? "" : " " + minutes % 60 + " 分钟");
    }
}
