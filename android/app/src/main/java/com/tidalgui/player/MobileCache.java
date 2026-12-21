package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

/**
 * One bounded cumulative patch per media server. The existing bin/json pair is the
 * checkpoint, so cold start never has to replay a chain of individual syncs.
 * Return null to request a new checkpoint on a large or incompatible change.
 */
final class MobileCache {
    private static final int MAX_CHANGES = 512;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final String base;
    final String revision;
    private final MobileDelta patch;
    private final List<TidalClient.Track> changes;

    private MobileCache(String base, String revision, MobileDelta patch, List<TidalClient.Track> changes) {
        this.base = base;
        this.revision = revision;
        this.patch = patch;
        this.changes = changes;
    }

    static MobileCache checkpoint(String revision) {
        return revision.startsWith("d1-") ? new MobileCache(revision, revision, null, new ArrayList<>()) : null;
    }

    /** Called after MobileDelta.merge has verified the server's final ordering and hash. */
    MobileCache advance(MobileDelta next, List<TidalClient.Track> merged, String newRevision) {
        if (next == null || !revision.equals(next.base) || next.positions.size() + next.removed.size() > MAX_CHANGES)
            return null;
        Set<Long> changed = new HashSet<>(), removed = new HashSet<>();
        for (TidalClient.Track t : changes) changed.add(t.id);
        if (patch != null) removed.addAll(patch.removed);
        for (Long id : next.removed) {
            changed.remove(id);
            removed.add(id);
        }
        for (int position : next.positions) {
            long id = merged.get(position).id;
            changed.add(id);
            removed.remove(id);
        }
        if (changed.size() + removed.size() > MAX_CHANGES) return null;
        MobileDelta combined = new MobileDelta();
        combined.total = merged.size();
        combined.idsHash = next.idsHash;
        combined.removed.addAll(removed);
        if (next.order != null || (patch != null && patch.order != null)) {
            if (merged.size() > 80000) return null;
            combined.order = new ArrayList<>(merged.size());
        }
        List<TidalClient.Track> upserts = new ArrayList<>(changed.size());
        // Recompute positions only for the cumulative set, including prior inserts
        // shifted by this sync's removals. Unchanged metadata is never serialized.
        for (int i = 0; i < merged.size() && (combined.order != null || !changed.isEmpty()); i++) {
            TidalClient.Track track = merged.get(i);
            if (combined.order != null) combined.order.add(track.id);
            if (changed.remove(track.id)) {
                combined.positions.add(i);
                upserts.add(track);
            }
        }
        if (!changed.isEmpty()) return null;
        return new MobileCache(base, newRevision, combined, upserts);
    }

    boolean save(File file, Map<String, List<Long>> playlists) {
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            JSONObject body = new JSONObject().put("base", base).put("revision", revision);
            JSONArray lists = new JSONArray();
            int members = 0;
            for (Map.Entry<String, List<Long>> entry : playlists.entrySet()) {
                members += entry.getValue().size();
                if (members > 100000) return false;
                lists.put(new JSONArray().put(entry.getKey()).put(new JSONArray(entry.getValue())));
            }
            body.put("lists", lists);
            if (patch != null) {
                JSONArray updates = new JSONArray();
                for (TidalClient.Track t : changes) updates.put(t.payload);
                body.put("total", patch.total).put("hash", patch.idsHash).put("tracks", updates)
                    .put("positions", new JSONArray(patch.positions)).put("removed", new JSONArray(patch.removed));
                if (patch.order != null) body.put("order", new JSONArray(patch.order));
            }
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) return false;
            CRC32 crc = new CRC32();
            crc.update(bytes);
            try (DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp))) {
                out.writeInt((int)crc.getValue());
                out.write(bytes);
            }
            return tmp.renameTo(file);
        } catch (Exception invalid) {
            return false;
        } finally {
            tmp.delete();
        }
    }

    /** All validation happens on private copies before publishing tracks or playlists. */
    static MobileCache restore(File file, String base, Map<Long, TidalClient.Track> tracks,
                               Map<String, List<Long>> playlists) {
        MobileCache original = checkpoint(base);
        long length = file.length();
        if (original == null || length <= 4 || length > MAX_BYTES + 4) return original;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            int checksum = in.readInt();
            byte[] bytes = new byte[(int)length - 4];
            in.readFully(bytes);
            CRC32 crc = new CRC32();
            crc.update(bytes);
            MobileDelta.check((int)crc.getValue() == checksum && in.read() == -1);
            JSONObject body = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            String revision = body.getString("revision");
            MobileDelta.check(base.equals(body.getString("base")) && revision.startsWith("d1-"));
            Map<Long, TidalClient.Track> restored = tracks;
            MobileDelta patch = null;
            List<TidalClient.Track> changes = new ArrayList<>();
            if (body.has("tracks")) {
                patch = new MobileDelta();
                patch.delta = patch.hasUpserts = patch.hasRemoved = patch.hasPositions = patch.listsUnchanged = true;
                patch.total = body.getInt("total");
                patch.idsHash = body.getString("hash");
                JSONArray updates = body.getJSONArray("tracks"), positions = body.getJSONArray("positions");
                MobileDelta.check(updates.length() == positions.length());
                for (int i = 0; i < updates.length(); i++) {
                    changes.add(new TidalClient.Track(updates.getJSONObject(i)));
                    patch.positions.add(positions.getInt(i));
                }
                JSONArray removed = body.getJSONArray("removed");
                for (int i = 0; i < removed.length(); i++) {
                    long id = removed.getLong(i);
                    // A post-checkpoint insert may also have been deleted since.
                    if (tracks.containsKey(id)) patch.removed.add(id);
                }
                if (body.has("order")) {
                    JSONArray order = body.getJSONArray("order");
                    patch.order = new ArrayList<>(order.length());
                    for (int i = 0; i < order.length(); i++) patch.order.add(order.getLong(i));
                }
                LinkedHashMap<Long, TidalClient.Track> working = new LinkedHashMap<>(tracks);
                List<TidalClient.Track> merged = patch.merge(working, changes);
                working.clear();
                for (TidalClient.Track t : merged) working.put(t.id, t);
                restored = working;
            } else {
                MobileDelta.check(base.equals(revision));
            }
            Map<String, List<Long>> restoredLists = new LinkedHashMap<>();
            JSONArray lists = body.getJSONArray("lists");
            for (int i = 0; i < lists.length(); i++) {
                JSONArray entry = lists.getJSONArray(i), ids = entry.getJSONArray(1);
                List<Long> members = new ArrayList<>(ids.length());
                for (int j = 0; j < ids.length(); j++) {
                    long id = ids.getLong(j);
                    if (restored.containsKey(id)) members.add(id);
                }
                restoredLists.put(entry.getString(0), members);
            }
            if (restored != tracks) {
                tracks.clear();
                tracks.putAll(restored);
            }
            playlists.clear();
            playlists.putAll(restoredLists);
            return new MobileCache(base, revision, patch, changes);
        } catch (Exception corrupt) {
            // A partial write or incompatible base leaves the full snapshot intact.
            return original;
        }
    }
}
