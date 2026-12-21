package com.tidalgui.player;

import org.junit.Test;
import org.json.JSONObject;
import java.util.*;
import java.io.IOException;
import static org.junit.Assert.*;

public class MobileDeltaTest {
    private final MobileDelta patch = new MobileDelta();
    private final LinkedHashMap<Long,TidalClient.Track> before = new LinkedHashMap<>();

    public MobileDeltaTest() throws Exception {
        for(long i=1; i<=3; i++)
            before.put(i,new TidalClient.Track(new JSONObject().put("id",i).put("title","Track "+i)));
        patch.delta=patch.hasUpserts=patch.hasRemoved=patch.hasPositions=patch.listsUnchanged=true;
        patch.total=3;
    }

    @Test public void reordersAndReusesUnchangedTracks() throws Exception {
        patch.order=Arrays.asList(3L,1L,2L);
        List<TidalClient.Track> expected=Arrays.asList(before.get(3L),before.get(1L),before.get(2L));
        patch.idsHash=MobileDelta.idsHash(expected);
        assertEquals(expected,patch.merge(before, Collections.emptyList()));
    }
    @Test public void deleteLastTracks() throws Exception {
        patch.total=0;
        patch.removed.addAll(before.keySet());
        patch.idsHash=MobileDelta.idsHash(Collections.emptyList());
        assertTrue(patch.merge(before,Collections.emptyList()).isEmpty());
    }
    @Test(expected=IOException.class) public void rejectsDuplicatePositions() throws Exception {
        patch.positions.addAll(Arrays.asList(0,0));
        patch.merge(before,Arrays.asList(before.get(1L),before.get(2L)));
    }
    @Test(expected=IOException.class) public void rejectsUnexpectedOrder() throws Exception {
        patch.idsHash=MobileDelta.idsHash(new ArrayList<>(before.values()));
        patch.order=Arrays.asList(3L,1L,2L);
        patch.merge(before,Collections.emptyList());
    }
    @Test(expected=IOException.class) public void rejectsUnknownDeletion() throws Exception {
        patch.removed.add(8L);
        patch.merge(before,Collections.emptyList());
    }
}
