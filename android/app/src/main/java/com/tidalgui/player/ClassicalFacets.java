package com.tidalgui.player;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Immutable snapshot of one source. A recording, never an individual movement, is the unit of search. */
final class ClassicalFacets {
    enum Field {
        COMPOSER("作曲家"), ERA("时期"), FORM("体裁"), PERFORMER("演出者"), CONDUCTOR("指挥"),
        ENSEMBLE("乐团"), LABEL("厂牌"), DECADE("年代"), QUALITY("音质"), EDITION("版本");

        final String title;
        Field(String title) { this.title = title; }
    }

    interface ArtistLookup {
        ClassicalArtist get(ClassicalMeta.PerformerEntry performer);
    }

    private static final int FIELD_COUNT = Field.values().length;
    private static final String[] EMPTY = new String[0];
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)((?:18|19|20)\\d)\\d(?!\\d)");
    // Keep code boundaries: Op. 67 must not match Op. 670 or the year on an unrelated album.
    private static final Pattern NUMBER = Pattern.compile(
            "(?<![a-z])(?:bwv|hwv|wwv|kv?|rv|op|woo|cd|d|s|l|m|h|r|wab|hob\\.?\\s*[ivx]+[a-z]?\\s*[:.]?)"
            + "\\.?\\s*\\d+[a-z]?(?![a-z0-9])(?:\\s*[,，]?\\s*(?:no\\.?|nr\\.?|/)\\s*\\d+[a-z]?(?![a-z0-9]))?");
    private static final Pattern WORDS = Pattern.compile("[\\s,，、;；]+");
    private static final Pattern MARKS = Pattern.compile("[^\\p{L}\\p{N}\\n]+");
    private final List<Row> rows = new ArrayList<>();

    ClassicalFacets(ClassicalMeta.Catalogue cat, ClassicalRelease.Index releases) {
        this(cat, releases, null, null);
    }

    ClassicalFacets(ClassicalMeta.Catalogue cat, ClassicalRelease.Index releases,
                    ClassicalGuide.Index guide, ArtistLookup artists) {
        checkCancelled();
        Set<ClassicalMeta.PerformanceEntry> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassicalMeta.WorkEntry work : cat.works) {
            checkCancelled();
            ClassicalGuide.Work note = guide == null ? null : guide.descriptions.get(work.key);
            ClassicalMeta.ComposerProfile composer = ClassicalMeta.composerProfile(work.composerKey, work.composer);
            String form = ClassicalMeta.classifyWorkForm(work.title);
            if (form.isEmpty() && note != null) form = note.form;
            String title = compact(work.title);
            String common = expanded(work.composer + "\n" + work.composerKey + "\n" + composer.era
                    + "\n" + form + "\n" + work.title + (note == null ? "" : "\n" + note.searchText));
            for (ClassicalMeta.PerformanceEntry take : work.performances) {
                checkCancelled();
                if (take.tracks.isEmpty() || !seen.add(take)) continue;
                ClassicalRelease release = releases == null ? null : releases.matches.get(take);
                Row row = new Row(work, take, title, common);
                row.add(Field.COMPOSER, composer.primaryName);
                row.add(Field.ERA, composer.era);
                row.add(Field.FORM, form);
                row.add(Field.LABEL, take.label.isEmpty() && release != null ? release.label : take.label);
                // The library's tag year is distinct from a verified recording date.
                Matcher year = YEAR.matcher(take.year);
                if (year.find()) row.add(Field.DECADE, year.group(1) + "0 年代");
                if (work.performances.size() > 1) row.add(Field.EDITION, "多版本");
                if (take.tracks.size() > 1) row.add(Field.EDITION, "多乐章");
                if (take.rehearsal()) row.add(Field.EDITION, "排练录音");
                row.indexCredits(take, artists);
                row.indexTracks(take, release, note);
                rows.add(row);
            }
        }
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private static String compact(String text) {
        return MARKS.matcher(LocalLibrary.normalizeSearchText(text)).replaceAll("");
    }

    private static String expanded(String text) {
        return MARKS.matcher(LocalLibrary.searchLabel(text)).replaceAll("");
    }

    private static String quality(TidalClient.Track track) {
        AudioSpec spec = AudioSpec.catalogue(track);
        String badge = track.payload.optString("audioBadge", track.payload.optString("audio_badge"));
        if (spec.format.isEmpty()) {
            String format = track.payload.optString("audioFormat", track.payload.optString("audio_format"));
            if (!format.isEmpty()) spec = AudioSpec.reported(format, badge, spec.bitDepth, spec.sampleRate, spec.bitrate);
        }
        if ("DSD".equals(spec.format)) return "DSD";
        if (spec.highlighted) return "Hi-Res";
        if (AudioSpec.isLosslessCodec(spec.format) || "WAV".equals(spec.format) || "AIFF".equals(spec.format)
                || "无损".equals(spec.badge)) return "无损";
        if (spec.format.isEmpty()) {
            String key = LocalLibrary.normalizeSearchText(badge);
            if (key.contains("dsd")) return "DSD";
            if (spec.bitDepth >= 24 || spec.sampleRate >= 88200 || key.contains("hi-res") || key.contains("24bit")) return "Hi-Res";
        }
        return spec.badge;
    }

    private static final class Row {
        final ClassicalPerformerProfile.Recording recording;
        final String title, common;
        final String[][] values = new String[FIELD_COUNT][];
        final List<ClassicalArtist> profiles = new ArrayList<>();
        String credits, details;
        Set<String> codes;

        Row(ClassicalMeta.WorkEntry work, ClassicalMeta.PerformanceEntry take, String title, String common) {
            recording = new ClassicalPerformerProfile.Recording(work, take);
            this.title = title;
            this.common = common;
            Arrays.fill(values, EMPTY);
        }

        void add(Field field, String value) {
            if (value == null || value.isEmpty()) return;
            String[] previous = values[field.ordinal()];
            for (String existing : previous) if (existing.equals(value)) return;
            String[] next = Arrays.copyOf(previous, previous.length + 1);
            next[previous.length] = value;
            values[field.ordinal()] = next;
        }

        void indexCredits(ClassicalMeta.PerformanceEntry take, ArtistLookup lookup) {
            StringBuilder text = new StringBuilder(take.performerLine);
            for (ClassicalMeta.PerformerEntry person : take.contributors) {
                ClassicalArtist artist = lookup == null ? null : lookup.get(person);
                String name = artist == null ? person.name : artist.name;
                String role = artist == null || artist.role.isEmpty() ? person.role : artist.role;
                add(Field.PERFORMER, name);
                if ("指挥".equals(role)) add(Field.CONDUCTOR, name);
                if ("乐团".equals(role)) add(Field.ENSEMBLE, name);
                text.append('\n').append(person.name).append('\n').append(person.key).append('\n').append(role);
                if (artist != null) {
                    profiles.add(artist);
                    text.append('\n').append(artist.name).append('\n').append(artist.latin);
                }
            }
            credits = expanded(text.toString());
        }

        void indexTracks(ClassicalMeta.PerformanceEntry take, ClassicalRelease release, ClassicalGuide.Work note) {
            StringBuilder titles = new StringBuilder(recording.work.title);
            StringBuilder details = new StringBuilder(take.album).append('\n')
                    .append(ClassicalRelease.summary(release, take.label, take.year));
            StringBuilder supplied = new StringBuilder();
            for (TidalClient.Track track : take.tracks) {
                checkCancelled();
                titles.append('\n').append(track.title).append('\n').append(track.rawOrigTitle())
                        .append('\n').append(track.payload.optString("work"));
                details.append('\n').append(track.artist).append('\n').append(track.rawOrigArtist())
                        .append('\n').append(track.rawOrigAlbum()).append('\n').append(track.payload.optString("composer"))
                        .append('\n').append(track.payload.optString("part"));
                String pinyin = track.payload.optString("pinyin");
                if (!pinyin.isEmpty()) supplied.append('\n').append(pinyin);
                add(Field.QUALITY, quality(track));
            }
            codes = ClassicalGuide.catalogueCodes(titles.toString());
            if (note != null) codes.addAll(note.codes);
            details.append('\n').append(titles);
            for (String movement : take.movementLabels) details.append('\n').append(movement);
            for (String[] field : values) for (String value : field) details.append('\n').append(value);
            this.details = supplied.length() == 0 ? expanded(details.toString()) : compact(details.append(supplied).toString());
        }

        boolean accepts(Map<Field, Set<String>> filters, Field skip) {
            if (filters == null || filters.isEmpty()) return true;
            for (Map.Entry<Field, Set<String>> entry : filters.entrySet()) {
                Set<String> selected = entry.getValue();
                if (entry.getKey() == skip || selected == null || selected.isEmpty()) continue;
                boolean found = false;
                for (String value : values[entry.getKey().ordinal()]) {
                    if (selected.contains(value)) { found = true; break; }
                }
                if (!found) return false;
            }
            return true;
        }

        int score(String word) {
            if (title.equals(word)) return 10;
            if (title.startsWith(word)) return 8;
            if (title.contains(word)) return 6;
            if (credits.contains(word)) return 5;
            if (common.contains(word)) return 4;
            for (ClassicalArtist artist : profiles) if (artist.matchesToken(word)) return 4;
            return details.contains(word) ? 1 : -1;
        }
    }

    private static final class Query {
        final Set<String> words = new LinkedHashSet<>();
        final Set<String> codes = new LinkedHashSet<>();

        Query(String text) {
            String input = LocalLibrary.normalizeSearchText(text);
            Matcher matcher = NUMBER.matcher(input);
            while (matcher.find()) codes.addAll(ClassicalGuide.catalogueCodes(matcher.group()));
            for (String part : WORDS.split(matcher.replaceAll(" "))) {
                String token = ClassicalGuide.normalized(part);
                if (!token.isEmpty()) words.add(token);
            }
        }

        int score(Row row) {
            for (String code : codes) {
                if (row.codes.contains(code)) continue;
                boolean parent = false;
                for (String value : row.codes) if (value.startsWith(code + "no")) { parent = true; break; }
                if (!parent) return -1;
            }
            int score = 0;
            for (String word : words) {
                int points = row.score(word);
                if (points < 0) return -1;
                score += points;
            }
            return score;
        }
    }

    List<ClassicalPerformerProfile.Recording> find(String query, Map<Field, Set<String>> filters) {
        checkCancelled();
        Query terms = new Query(query);
        List<ClassicalPerformerProfile.Recording> found = new ArrayList<>();
        // Group by score to retain the catalogue's work and edition order on ties.
        Map<Integer, List<ClassicalPerformerProfile.Recording>> ranked = new java.util.TreeMap<>(Collections.reverseOrder());
        for (Row row : rows) {
            checkCancelled();
            if (!row.accepts(filters, null)) continue;
            int score = terms.score(row);
            if (score == 0) found.add(row.recording);
            else if (score > 0) ranked.computeIfAbsent(score, ignored -> new ArrayList<>()).add(row.recording);
        }
        for (List<ClassicalPerformerProfile.Recording> group : ranked.values()) found.addAll(group);
        return found;
    }

    Map<String, Integer> options(Field field, String query, Map<Field, Set<String>> filters) {
        checkCancelled();
        Query terms = new Query(query);
        Map<String, Integer> counts = new HashMap<>();
        Set<String> selected = filters == null ? null : filters.get(field);
        if (selected != null) for (String value : selected) counts.put(value, 0);
        for (Row row : rows) {
            checkCancelled();
            if (!row.accepts(filters, field) || terms.score(row) < 0) continue;
            for (String value : row.values[field.ordinal()]) counts.put(value, counts.getOrDefault(value, 0) + 1);
        }
        List<String> keys = new ArrayList<>(counts.keySet());
        if (field == Field.DECADE) keys.sort(Collections.reverseOrder());
        else if (field == Field.ERA) {
            List<String> order = Arrays.asList(ClassicalMeta.ERA_ORDER);
            keys.sort((a, b) -> Integer.compare(order.indexOf(a), order.indexOf(b)));
        } else keys.sort((a, b) -> {
            int count = Integer.compare(counts.get(b), counts.get(a));
            return count != 0 ? count : a.compareTo(b);
        });
        Map<String, Integer> result = new LinkedHashMap<>();
        for (String key : keys) result.put(key, counts.get(key));
        return result;
    }
}
