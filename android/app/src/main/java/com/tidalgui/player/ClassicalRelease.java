package com.tidalgui.player;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Locale;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Verified release notes are a read-only layer over the original library tags. */
final class ClassicalRelease {
    final String id, album, yearTag, titleMarker, label, recorded, source, recordedSource, note;
    private final Set<String> artists = new HashSet<>();
    private static Directory cached;
    private static final String SPLIT = "\0release:";

    static boolean splitAlbum(String key) {
        return key != null && key.contains(SPLIT);
    }

    private ClassicalRelease(JSONObject row) {
        id = value(row, "id");
        album = value(row, "album");
        yearTag = value(row, "yearTag");
        titleMarker = value(row, "titleMarker");
        label = value(row, "label");
        recorded = value(row, "recorded");
        source = https(value(row, "source"));
        recordedSource = https(value(row, "recordedSource"));
        note = value(row, "note");
        JSONArray people = row.optJSONArray("artists");
        if (people != null) for (int i = 0; i < people.length(); i++) {
            if (!(people.opt(i) instanceof String)) continue;
            String name = people.optString(i).trim();
            if (!name.isEmpty()) artists.add(name);
        }
    }

    static synchronized Directory directory(Context context) {
        if (cached == null) {
            try (InputStream input = context.getAssets().open("classical/releases.json")) {
                cached = Directory.parse(TidalClient.readText(input, 2 * 1024 * 1024));
            } catch (IOException | JSONException ignored) {
                cached = new Directory();
            }
        }
        return cached;
    }

    private static String https(String address) {
        return address.startsWith("https://") ? ClassicalArtist.webLink(address) : "";
    }

    private static String value(JSONObject data, String key) {
        return data.isNull(key) ? "" : data.optString(key).trim();
    }

    private static String original(TidalClient.Track track, String snake, String camel, String display) {
        String name = value(track.payload, snake);
        if (name.isEmpty()) name = value(track.payload, camel);
        return name.isEmpty() ? display.trim() : name;
    }

    private static String albumOf(TidalClient.Track track) {
        return original(track, "orig_album", "origAlbum", track.album);
    }

    private boolean acceptsYear(String year) {
        return yearTag.isEmpty() || ("-".equals(yearTag) ? year.isEmpty() : yearTag.equals(year));
    }

    private boolean acceptsLabel(String tagged) {
        return tagged.isEmpty() || label.equalsIgnoreCase(tagged);
    }

    /** A legacy work grouping can contain two different releases sharing a translated title. */
    static final class Tags {
        private String album, label = "", year = "";
        private long albumId;
        private boolean mixed;

        void add(TidalClient.Track track) {
            String rawAlbum = albumOf(track);
            String rawLabel = value(track.payload, "label");
            String rawYear = value(track.payload, "year");
            if (album != null && !album.equals(rawAlbum)
                    || albumId != 0 && track.albumId != 0 && albumId != track.albumId
                    || !year.isEmpty() && !rawYear.isEmpty() && !year.equals(rawYear)
                    || !label.isEmpty() && !rawLabel.isEmpty() && !label.equalsIgnoreCase(rawLabel)) {
                mixed = true;
            }
            album = rawAlbum;
            if (albumId == 0) albumId = track.albumId;
            if (year.isEmpty()) year = rawYear;
            if (label.isEmpty()) label = rawLabel;
        }

        String year() { return mixed ? "" : year; }
        String label() { return mixed ? "" : label; }
    }

    static final class Directory {
        private final Map<String, List<ClassicalRelease>> byAlbum = new HashMap<>();

        static Directory parse(String data) throws JSONException {
            JSONArray rows = new JSONArray(data);
            Directory directory = new Directory();
            Set<String> ids = new HashSet<>(), repeated = new HashSet<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                ClassicalRelease release = new ClassicalRelease(row);
                if (!release.id.matches("[a-z0-9]+") || release.album.isEmpty() || release.artists.isEmpty()
                        || release.label.isEmpty() || release.source.isEmpty()) continue;
                if (!ids.add(release.id)) repeated.add(release.id);
                directory.byAlbum.computeIfAbsent(release.album, ignored -> new ArrayList<>()).add(release);
            }
            if (!repeated.isEmpty()) {
                for (List<ClassicalRelease> list : directory.byAlbum.values()) {
                    list.removeIf(release -> repeated.contains(release.id));
                }
            }
            return directory;
        }

        ClassicalRelease match(TidalClient.Track track) {
            if (track == null) return null;
            List<ClassicalRelease> candidates = byAlbum.get(albumOf(track));
            if (candidates == null) return null;
            String artist = original(track, "orig_artist", "origArtist", track.artist);
            String albumArtist = original(track, "orig_album_artist", "origAlbumArtist",
                    original(track, "album_artist", "albumArtist", ""));
            String year = value(track.payload, "year");
            ClassicalRelease selected = null;
            for (ClassicalRelease candidate : candidates) {
                if (!candidate.acceptsYear(year)
                        || !(candidate.artists.contains(artist) || candidate.artists.contains(albumArtist))) continue;
                if (!candidate.titleMarker.isEmpty() && !track.title.contains(candidate.titleMarker)
                        && !track.rawOrigTitle().contains(candidate.titleMarker)) continue;
                if (selected != null) return null;
                selected = candidate;
            }
            // Never use the label as a tiebreaker between otherwise ambiguous releases.
            return selected != null && selected.acceptsLabel(value(track.payload, "label")) ? selected : null;
        }

        /** Split a display title only after two distinct editions are positively identified.
         * Unidentified tracks stay together, never assigned to either verified edition. */
        Map<TidalClient.Track, String> editionSuffixes(List<TidalClient.Track> tracks) {
            Map<String, String> first = new HashMap<>();
            Set<String> conflicts = new HashSet<>();
            for (TidalClient.Track track : tracks) {
                ClassicalRelease release = match(track);
                if (release == null || track.album.trim().isEmpty()) continue;
                String title = track.album.trim().toLowerCase(Locale.ROOT);
                String previous = first.putIfAbsent(title, release.id);
                if (previous != null && !previous.equals(release.id)) conflicts.add(title);
            }
            if (conflicts.isEmpty()) return Collections.emptyMap();
            Map<TidalClient.Track, String> suffixes = new IdentityHashMap<>();
            for (TidalClient.Track track : tracks) {
                if (!conflicts.contains(track.album.trim().toLowerCase(Locale.ROOT))) continue;
                ClassicalRelease release = match(track);
                suffixes.put(track, SPLIT + (release == null ? "?" : release.id));
            }
            return suffixes;
        }

        ClassicalRelease match(List<TidalClient.Track> tracks) {
            if (tracks == null || tracks.isEmpty()) return null;
            ClassicalRelease selected = null;
            Tags tags = new Tags();
            for (TidalClient.Track track : tracks) {
                ClassicalRelease candidate = match(track);
                if (candidate == null || selected != null && selected != candidate) return null;
                tags.add(track);
                if (tags.mixed) return null;
                selected = candidate;
            }
            return selected;
        }

        ClassicalRelease match(ClassicalMeta.PerformanceEntry version) {
            if (version == null) return null;
            ClassicalRelease release = match(version.tracks);
            if (release == null || !release.acceptsLabel(version.label)) return null;
            return version.year.isEmpty() || release.acceptsYear(version.year) ? release : null;
        }
    }

    /** Rebuilt only when the current library changes, never from the full unfiltered library. */
    static final class Index {
        final Map<ClassicalMeta.PerformanceEntry, ClassicalRelease> matches = new IdentityHashMap<>();
        final Map<String, List<ClassicalPerformerProfile.Recording>> byLabel = new HashMap<>();
        final List<String> labels = new ArrayList<>();

        Index(ClassicalMeta.Catalogue catalogue, Directory directory) {
            for (ClassicalMeta.WorkEntry work : catalogue.works) {
                for (ClassicalMeta.PerformanceEntry version : work.performances) {
                    if (version.tracks.isEmpty()) continue;
                    ClassicalRelease release = directory.match(version);
                    if (release != null) matches.put(version, release);
                    String label = label(version);
                    if (label.isEmpty()) continue;
                    byLabel.computeIfAbsent(label, ignored -> new ArrayList<>())
                            .add(new ClassicalPerformerProfile.Recording(work, version));
                }
            }
            labels.addAll(byLabel.keySet());
            labels.sort((a, b) -> {
                int count = Integer.compare(byLabel.get(b).size(), byLabel.get(a).size());
                return count != 0 ? count : a.compareTo(b);
            });
        }

        private String label(ClassicalMeta.PerformanceEntry version) {
            ClassicalRelease release = matches.get(version);
            return !version.label.isEmpty() || release == null ? version.label : release.label;
        }

        String summary(ClassicalMeta.PerformanceEntry version) {
            return ClassicalRelease.summary(matches.get(version), version.label, version.year);
        }
    }

    static String summary(ClassicalRelease release, String label, String year) {
        String text = label.isEmpty() && release != null ? release.label : label;
        if (release != null && !release.recorded.isEmpty()) text += " · 录音 " + release.recorded;
        if (!year.isEmpty()) text += (text.isEmpty() ? "" : " · ") + "标签年份 " + year;
        return text;
    }
}
