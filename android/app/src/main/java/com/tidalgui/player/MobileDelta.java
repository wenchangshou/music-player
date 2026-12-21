package com.tidalgui.player;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

/** Applies a validated patch to a private copy. Existing tracks keep their decoded metadata. */
final class MobileDelta {
    String base = "", idsHash = "";
    int total = -1;
    boolean delta, listsUnchanged, hasFull, hasUpserts, hasPlaylists, hasRemoved, hasPositions;
    final List<Long> removed = new ArrayList<>();
    final List<Integer> positions = new ArrayList<>();
    List<Long> order;
    int inserted, updated;

    static String idsHash(List<TidalClient.Track> tracks) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            ByteBuffer bytes = ByteBuffer.allocate(8192);
            for (TidalClient.Track t : tracks) {
                if (bytes.remaining() < 8) {
                    hash.update(bytes.array());
                    bytes.clear();
                }
                bytes.putLong(t.id);
            }
            hash.update(bytes.array(),0,bytes.position());
            StringBuilder out = new StringBuilder(64);
            for (byte b : hash.digest()) {
                out.append(Character.forDigit((b & 255) >>> 4,16));
                out.append(Character.forDigit(b & 15,16));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static void check(boolean ok) throws IOException {
        if (!ok) throw new IOException("曲库数据校验失败");
    }

    void verify(List<TidalClient.Track> tracks) throws IOException {
        check(total == tracks.size() && idsHash.equals(idsHash(tracks)));
    }

    List<TidalClient.Track> merge(LinkedHashMap<Long,TidalClient.Track> previous,
                                  List<TidalClient.Track> changes) throws IOException {
        check(delta && !hasFull && hasUpserts && (hasPlaylists != listsUnchanged) && hasRemoved && hasPositions
                && total >= 0 && total <= previous.size()+changes.size() && positions.size()==changes.size());
        HashSet<Long> touched = new HashSet<>();
        for (Long id : removed) check(touched.add(id) && previous.remove(id)!=null);
        for (TidalClient.Track track : changes) {
            check(track.id!=0 && touched.add(track.id));
            if (previous.remove(track.id)==null) inserted++;
            else updated++;
        }
        check(previous.size()+changes.size()==total);
        int last=-1;
        for (int pos : positions) {
            check(pos>last && pos<total);
            last=pos;
        }
        List<TidalClient.Track> result = new ArrayList<>(total);
        if (order!=null) {
            check(order.size()==total);
            for (TidalClient.Track track : changes) previous.put(track.id,track);
            for (Long id : order) {
                TidalClient.Track track=previous.remove(id);
                check(track!=null);
                result.add(track);
            }
            for (int i=0;i<changes.size();i++) check(result.get(positions.get(i))==changes.get(i));
        } else {
            java.util.Iterator<TidalClient.Track> kept = previous.values().iterator();
            int j=0;
            for (int i=0;i<total;i++) {
                if (j<positions.size() && positions.get(j)==i) result.add(changes.get(j++));
                else result.add(kept.next());
            }
        }
        verify(result);
        return result;
    }
}
