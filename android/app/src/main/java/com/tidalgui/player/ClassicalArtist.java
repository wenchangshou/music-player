package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.URI;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Bundled editorial material. Names identify a profile only when an entire curated name matches. */
final class ClassicalArtist {
    final String id, name, latin, years, role, origin, bio, listen, source;
    final String imagePath, subject, credit, imageSource, license, licenseUrl;
    final int position;
    final ClassicalArtistPick pick;
    private final Set<String> names = new HashSet<>();

    private ClassicalArtist(JSONObject data) {
        id = data.optString("id").trim();
        name = data.optString("name").trim();
        latin = data.optString("latin").trim();
        years = data.optString("years").trim();
        role = data.optString("role").trim();
        origin = data.optString("origin").trim();
        bio = data.optString("bio").trim();
        listen = data.optString("listen").trim();
        source = webLink(data.optString("source"));
        pick = ClassicalArtistPick.parse(data.optJSONObject("pick"));
        names.add(ClassicalGuide.normalized(name));
        names.add(ClassicalGuide.normalized(latin));
        JSONArray aliases = data.optJSONArray("aliases");
        for (int i = 0; aliases != null && i < aliases.length(); i++) {
            names.add(ClassicalGuide.normalized(aliases.optString(i)));
        }
        names.remove("");

        JSONObject image = data.optJSONObject("image");
        String ext = image == null ? "" : image.optString("ext", "jpg");
        imagePath = ("jpg".equals(ext) || "png".equals(ext)) && id.matches("[a-z][a-z0-9_]*")
                ? "classical/portraits/artist_" + id + "." + ext : "";
        position = image == null ? 50 : Math.max(0, Math.min(100, image.optInt("position", 50)));
        subject = image == null ? "" : image.optString("subject").trim();
        credit = image == null ? "" : image.optString("credit").trim();
        imageSource = image == null ? "" : webLink(image.optString("url"));
        license = image == null ? "" : image.optString("license").trim();
        licenseUrl = image == null ? "" : webLink(image.optString("licenseUrl"));
    }

    static String webLink(String address) {
        try {
            URI url = URI.create(address.trim());
            if (url.getHost() != null && url.getUserInfo() == null
                    && ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme()))) {
                return url.toString();
            }
        } catch (IllegalArgumentException ignored) {}
        return "";
    }

    boolean orchestra() {
        return "乐团".equals(role);
    }

    /** Substrings are allowed for a typed search, never for identifying someone in the catalogue. */
    boolean matchesToken(String normalizedToken) {
        if (normalizedToken.isEmpty()) return false;
        for (String alias : names) if (alias.contains(normalizedToken)) return true;
        return role.contains(normalizedToken) || origin.contains(normalizedToken);
    }

    static final class Directory {
        private final Map<String, ClassicalArtist> byName = new HashMap<>();

        static Directory parse(String data) throws JSONException {
            Directory directory = new Directory();
            JSONArray entries = new JSONArray(data);
            for (int i = 0; i < entries.length(); i++) {
                JSONObject row = entries.optJSONObject(i);
                if (row == null) continue;
                ClassicalArtist artist = new ClassicalArtist(row);
                if (artist.name.isEmpty() || artist.id.isEmpty()) continue;
                for (String key : artist.names) {
                    // If two profiles claim one alias, that alias alone cannot identify either.
                    directory.byName.put(key, directory.byName.containsKey(key) ? null : artist);
                }
            }
            return directory;
        }

        ClassicalArtist find(ClassicalMeta.PerformerEntry performer) {
            ClassicalArtist key = byName.get(ClassicalGuide.normalized(performer.key));
            ClassicalArtist display = byName.get(ClassicalGuide.normalized(performer.name));
            if (key != null && display != null && key != display) return null;
            return key != null ? key : display;
        }
    }
}
