package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offline reference material, kept separate from the user's playable catalogue. */
final class ClassicalGuide {
    final Map<String, Composer> composers = new LinkedHashMap<>();
    final List<Work> works = new ArrayList<>();
    final List<ClassicalCycle> cycles = new ArrayList<>();

    static ClassicalGuide parse(String data) throws JSONException {
        ClassicalGuide guide = new ClassicalGuide();
        JSONObject root = new JSONObject(data);
        JSONArray composers = root.getJSONArray("composers");
        for (int i = 0; i < composers.length(); i++) {
            Composer composer = new Composer(composers.getJSONObject(i));
            guide.composers.put(composer.key, composer);
            guide.works.addAll(composer.works);
        }
        JSONArray cycles = root.optJSONArray("cycles");
        for (int i = 0; cycles != null && i < cycles.length(); i++) {
            ClassicalCycle cycle = new ClassicalCycle(cycles.getJSONObject(i), guide);
            if (!cycle.parts.isEmpty()) guide.cycles.add(cycle);
        }
        return guide;
    }

    boolean applyIntroductions(Map<String, String> overrides) {
        if (overrides == null || overrides.isEmpty()) return false;
        boolean changed = false;
        for (Work work : works) {
            String key = work.composer.key + "::" + work.code;
            if (!overrides.containsKey(key)) continue;
            String next = overrides.get(key);
            if (work.setIntroduction(next == null ? "" : next)) changed = true;
        }
        return changed;
    }

    static final class Composer {
        final String key, name, fullName, latin, origin, era, years, bio;
        final String source, imageSource, imageCredit, imageLicense, licenseUrl;
        final int portraitY;
        final List<String[]> timeline = new ArrayList<>();
        final List<Work> works = new ArrayList<>();
        final String searchText;

        Composer(JSONObject json) throws JSONException {
            key = json.getString("key");
            name = json.getString("name");
            fullName = json.optString("fullName", name);
            latin = json.optString("latin");
            origin = json.optString("origin");
            era = json.optString("era");
            years = json.optString("years");
            bio = json.optString("bio");
            JSONObject image = json.optJSONObject("image");
            source = ClassicalArtist.webLink(json.optString("source"));
            imageSource = image == null ? "" : ClassicalArtist.webLink(image.optString("url"));
            imageCredit = image == null ? "" : image.optString("credit").trim();
            imageLicense = image == null ? "" : image.optString("license").trim();
            licenseUrl = image == null ? "" : ClassicalArtist.webLink(image.optString("licenseUrl"));
            int position = json.optInt("portraitY", 25);
            portraitY = Math.max(0, Math.min(100, image == null ? position : image.optInt("position", position)));
            searchText = normalized(key + name + fullName + latin + origin + era + years);
            JSONArray events = json.optJSONArray("timeline");
            for (int i = 0; events != null && i < events.length(); i++) {
                JSONArray event = events.getJSONArray(i);
                timeline.add(new String[]{event.getString(0), event.getString(1)});
            }
            JSONArray pieces = json.optJSONArray("works");
            for (int i = 0; pieces != null && i < pieces.length(); i++) {
                works.add(new Work(this, pieces.getJSONObject(i)));
            }
        }
    }

    static final class Work {
        final Composer composer;
        final String title, english, code, form, note, movementSource;
        private final String baseSearchText;
        volatile String introduction, searchText;
        final int movements;
        final Set<String> codes = new LinkedHashSet<>();
        final Set<String> titles = new LinkedHashSet<>();

        Work(Composer composer, JSONObject json) throws JSONException {
            this.composer = composer;
            title = json.getString("title");
            english = json.optString("english");
            code = json.optString("code");
            form = json.optString("form");
            introduction = json.optString("introduction");
            note = json.optString("note");
            movements = json.optInt("movements");
            movementSource = ClassicalArtist.webLink(json.optString("movementSource"));
            codes.addAll(catalogueCodes(code));
            if (codes.isEmpty()) {
                for (String name : new String[]{title, english, code}) {
                    if (!name.isEmpty()) titles.add(normalized(name));
                }
            }
            StringBuilder text = new StringBuilder(composer.searchText).append(normalized(form + code + title + english + note));
            JSONArray aliases = json.optJSONArray("aliases");
            for (int i = 0; aliases != null && i < aliases.length(); i++) {
                String alias = aliases.getString(i).trim();
                text.append(normalized(alias));
                // A nickname may identify just one movement (e.g. Clair de lune) or an entire cycle.
                if (CODE.matcher(alias).matches() || SYMPHONY.matcher(alias).matches()) codes.addAll(catalogueCodes(alias));
            }
            for (String value : codes) text.append(value);
            baseSearchText = text.toString();
            searchText = introduction.isEmpty() ? baseSearchText : baseSearchText + normalized(introduction);
        }

        boolean setIntroduction(String next) {
            String value = next == null ? "" : next;
            if (value.equals(introduction)) return false;
            introduction = value;
            searchText = value.isEmpty() ? baseSearchText : baseSearchText + normalized(value);
            return true;
        }

        boolean matchesQuery(String input) {
            // Parse catalogue references before splitting on spaces so "KV 525"
            // matches K. 525 and Op. 28 No. 1 cannot match No. 15.
            String value = Normalizer.normalize(input, Normalizer.Form.NFKC);
            Matcher matcher = CODE.matcher(value);
            while (matcher.find()) {
                String needle = numberKey(matcher);
                boolean found = false;
                for (String number : codes) {
                    if (number.equals(needle) || number.startsWith(needle + "no")) {
                        found = true;
                        break;
                    }
                }
                if (!found) return false;
            }
            return matches(searchText, matcher.replaceAll(" ").trim().split("\\s+"));
        }

        String query() {
            String titlePart = code.isEmpty() ? (english.isEmpty() ? title : english) : code;
            return composer.key + " " + titlePart;
        }
    }

    private static final Pattern MARKS = Pattern.compile("[^\\p{L}\\p{N}]");
    private static final Pattern CODE = Pattern.compile(
            "(?i)(?<![a-z])((?:bwv|hwv|wwv|kv?|rv|op|woo|cd|d|s|l|m|h|r|wab|hob\\.?\\s*[ivx]+[a-z]?\\s*[:.]?)"
                    + "\\.?\\s*\\d+[a-z]?)(?![a-z0-9])(?:\\s*[,，]?\\s*(?:no\\.?|nr\\.?|/)\\s*(\\d+[a-z]?)(?![a-z0-9]))?");
    private static final Pattern SYMPHONY = Pattern.compile(
            "(?i)\\b(?:symphony|symphonie|sinfonie)\\s*(?:no|nr)?\\.?\\s*(\\d+)(?![a-z0-9])"
                    + "|第([一二三四五六七八九]|\\d+)号?交响曲");

    static String normalized(String value) {
        return MARKS.matcher(Normalizer.normalize(value, Normalizer.Form.NFKD)
                .toLowerCase(Locale.ROOT)).replaceAll("");
    }

    static boolean matches(String text, String[] tokens) {
        for (String token : tokens) if (!text.contains(normalized(token))) return false;
        return true;
    }

    private static String numberKey(Matcher match) {
        String key = normalized(match.group(1));
        if (key.startsWith("kv")) key = "k" + key.substring(2);
        return match.group(2) == null ? key : key + "no" + match.group(2).toLowerCase(Locale.ROOT);
    }

    static Set<String> catalogueCodes(String value) {
        Set<String> out = new LinkedHashSet<>();
        String text = Normalizer.normalize(value, Normalizer.Form.NFKC);
        Matcher match = CODE.matcher(text);
        while (match.find()) out.add(numberKey(match));
        // Mahler's symphonies use conventional titles in lieu of opus numbers.
        Matcher symphony = SYMPHONY.matcher(text);
        if (out.isEmpty() && symphony.find()) {
            String n = symphony.group(1) != null ? symphony.group(1) : symphony.group(2);
            int chinese = "〇一二三四五六七八九".indexOf(n);
            out.add("symphonyno" + (chinese > 0 ? String.valueOf(chinese) : n));
        }
        return out;
    }

    /** Bind each library work once on catalogue rebuild, not during view rendering. */
    static final class Index {
        final Map<Work, List<ClassicalMeta.WorkEntry>> entries = new HashMap<>();
        final Map<String, Work> descriptions = new HashMap<>();
        final Map<ClassicalCycle, List<ClassicalCycle.Edition>> cycles = new LinkedHashMap<>();
        private final Map<String, ClassicalMeta.WorkEntry> linked = new HashMap<>();
        private final Map<ClassicalMeta.PerformanceEntry, ClassicalMeta.WorkEntry> origins = new IdentityHashMap<>();
        private final Map<String, String> sourceCodes = new HashMap<>();
        final Map<ClassicalMeta.PerformanceEntry, ClassicalCoverage> coverage = new IdentityHashMap<>();
        private final Set<ClassicalMeta.PerformanceEntry> inferred = new HashSet<>();

        Index(ClassicalGuide guide, ClassicalMeta.Catalogue catalogue) {
            for (ClassicalMeta.WorkEntry entry : catalogue.works) {
                Composer composer = guide.composers.get(entry.composerKey);
                if (composer == null) continue;
                Set<String> codes = catalogueCodes(entry.title);
                // Cloud titles may be translated. Only consult work and track metadata,
                // never an album title which could refer to several compositions.
                String sourceTitle = entry.title;
                if (codes.isEmpty()) {
                    for (ClassicalMeta.PerformanceEntry recording : entry.performances) {
                        TidalClient.Track sample = recording.sample();
                        if (sample == null) continue;
                        for (String value : new String[]{sample.payload.optString("work"), sample.title, sample.rawOrigTitle()}) {
                            Set<String> extra = catalogueCodes(value);
                            if (codes.isEmpty() && !extra.isEmpty()) sourceTitle = value;
                            codes.addAll(extra);
                        }
                    }
                }
                String name = normalized(entry.title);
                Work found = null;
                for (Work work : composer.works) {
                    // Explicit conflicting catalogue numbers take precedence over similar titles.
                    boolean match = !work.codes.isEmpty() ? !Collections.disjoint(codes, work.codes)
                            : codes.isEmpty() && work.titles.contains(name);
                    // A known RV number cannot override a different Op. 8 subnumber, even
                    // when that other concerto is outside our curated catalogue.
                    if (match && work.codes.size() > 1 && !work.codes.containsAll(codes)) continue;
                    if (!match) continue;
                    if (found != null) {
                        found = null; // Multiple plausible works: do not imply a recording exists.
                        break;
                    }
                    found = work;
                }
                if (found == null) continue;
                entries.computeIfAbsent(found, k -> new ArrayList<>()).add(entry);
                descriptions.put(entry.key, found);
                Matcher number = CODE.matcher(Normalizer.normalize(sourceTitle, Normalizer.Form.NFKC));
                while (number.find()) {
                    if (!found.codes.contains(numberKey(number))) continue;
                    sourceCodes.put(entry.key, number.group());
                    break;
                }
                for (ClassicalMeta.PerformanceEntry p : entry.performances) {
                    origins.put(p, entry);
                    if (found.movements > 0) coverage.put(p, ClassicalCoverage.inspect(p, found.movements));
                    if (p.sample() != null && !found.codes.isEmpty() && !ClassicalCycle.hasWorkNumber(p.sample(), found)) {
                        inferred.add(p);
                    }
                }
            }
            for (Map.Entry<Work, List<ClassicalMeta.WorkEntry>> group : entries.entrySet()) {
                List<ClassicalMeta.WorkEntry> all = group.getValue();
                if (all.size() < 2 || group.getKey().codes.isEmpty()) continue;
                // Different entry points retain their own key, primary recording and title.
                // These are presentation views only; no changes to the library or its queues.
                for (ClassicalMeta.WorkEntry anchor : all) {
                    ClassicalMeta.WorkEntry view = new ClassicalMeta.WorkEntry(
                            anchor.key, anchor.title, anchor.composerKey, anchor.composer);
                    Set<Set<Long>> seen = new HashSet<>();
                    addRecordings(view, anchor, seen);
                    for (ClassicalMeta.WorkEntry other : all) {
                        if (other != anchor) addRecordings(view, other, seen);
                    }
                    linked.put(anchor.key, view);
                }
            }
            for (ClassicalCycle cycle : guide.cycles) {
                List<ClassicalCycle.Edition> editions = cycle.completeEditions(this);
                if (!editions.isEmpty()) cycles.put(cycle, editions);
            }
        }

        private static void addRecordings(ClassicalMeta.WorkEntry view, ClassicalMeta.WorkEntry source,
                                          Set<Set<Long>> seen) {
            for (ClassicalMeta.PerformanceEntry p : source.performances) {
                Set<Long> ids = new HashSet<>();
                for (TidalClient.Track track : p.tracks) {
                    if (track.id == 0) {
                        ids.clear(); // No reliable identity, retain separate editions.
                        break;
                    }
                    ids.add(track.id);
                }
                if (ids.isEmpty() || seen.add(ids)) view.performances.add(p);
            }
        }

        ClassicalMeta.WorkEntry display(ClassicalMeta.WorkEntry entry) {
            return linked.getOrDefault(entry.key, entry);
        }

        boolean linked(ClassicalMeta.WorkEntry entry) {
            return linked.containsKey(entry.key);
        }

        String sourceCode(ClassicalMeta.PerformanceEntry p) {
            ClassicalMeta.WorkEntry source = origins.get(p);
            if (source == null || !linked(source)) return "";
            String label = sourceCodes.getOrDefault(source.key, descriptions.get(source.key).code);
            return inferred.contains(p) ? label + "（推断）" : label;
        }

        List<ClassicalMeta.PerformanceEntry> complete(ClassicalMeta.WorkEntry work) {
            List<ClassicalMeta.PerformanceEntry> result = new ArrayList<>();
            for (ClassicalMeta.PerformanceEntry take : work.performances) {
                ClassicalCoverage check = coverage.get(take);
                if (check != null && check.status == ClassicalCoverage.Status.COMPLETE) result.add(take);
            }
            return result;
        }

        String selectionKey(ClassicalMeta.PerformanceEntry p) {
            ClassicalMeta.WorkEntry source = origins.get(p);
            return source == null ? p.key : source.key.length() + ":" + source.key + p.key;
        }

        /** Rank only the initial pair. Explicit A/B choices must survive re-rendering. */
        int[] initialPair(ClassicalMeta.WorkEntry work, int selectedA, int selectedB, int playing) {
            List<ClassicalMeta.PerformanceEntry> versions = work.performances;
            if (selectedA >= 0 && selectedB >= 0 && selectedA != selectedB) return new int[]{selectedA, selectedB};
            if (!linked(work) && selectedA < 0 && playing != selectedB) selectedA = playing;
            int best = -1;
            int[] pair = {0, 1};
            for (int i = 0; i < versions.size(); i++) {
                if (selectedA >= 0 && i != selectedA) continue;
                ClassicalMeta.PerformanceEntry left = versions.get(i);
                for (int j = 0; j < versions.size(); j++) {
                    if (i == j || selectedB >= 0 && j != selectedB) continue;
                    ClassicalMeta.PerformanceEntry right = versions.get(j);
                    boolean multi = left.tracks.size() > 1 && right.tracks.size() > 1;
                    boolean equal = left.tracks.size() == right.tracks.size();
                    boolean across = origins.get(left) != origins.get(right);
                    int score = (!left.rehearsal() && !right.rehearsal() ? 64 : 0)
                            + (multi ? 32 : 0) + (equal ? 16 : 0) + (across ? 8 : 0)
                            + (!inferred.contains(left) && !inferred.contains(right) ? 4 : 0)
                            + (playing == i ? 2 : 0) + (i == 0 ? 1 : 0);
                    if (score <= best) continue;
                    best = score;
                    pair[0] = i;
                    pair[1] = j;
                }
            }
            return pair;
        }

        List<ClassicalMeta.WorkEntry> recordings(Work work) {
            return entries.getOrDefault(work, Collections.emptyList());
        }

        int count(Work work) {
            List<ClassicalMeta.WorkEntry> all = recordings(work);
            if (!all.isEmpty() && linked(all.get(0))) return display(all.get(0)).performances.size();
            int n = 0;
            for (ClassicalMeta.WorkEntry entry : all) n += entry.performances.size();
            return n;
        }
    }
}
