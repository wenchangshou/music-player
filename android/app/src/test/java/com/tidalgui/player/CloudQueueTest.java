package com.tidalgui.player;

import org.junit.Test;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.Assert.*;

public class CloudQueueTest {
    private TidalClient.Track song(long id) throws Exception {
        return new TidalClient.Track(new JSONObject().put("id", id).put("title", "Song " + id));
    }

    @Test public void appendDeduplicatesByIdAndDestination() throws Exception {
        CloudQueue q = new CloudQueue();
        q.add(Arrays.asList(song(1), song(2)), false);
        assertEquals(1, q.add(Arrays.asList(song(2), song(3)), false).size());
        assertEquals(1, q.add(Collections.singletonList(song(1)), true).size());
        assertEquals(4, q.count());
        assertTrue(q.snapshot().get(3).export);
        assertEquals(3, q.snapshot().get(2).id);
    }

    @Test public void retryOnePreservesOtherFailuresAndPause() throws Exception {
        CloudQueue q = new CloudQueue();
        List<CloudQueue.Job> jobs = q.add(Arrays.asList(song(1), song(2), song(3)), false);
        q.finish(jobs.get(0), "错误一");
        q.finish(jobs.get(1), "错误二");
        q.toggle();
        q.add(Collections.singletonList(song(1)), false);
        assertTrue(q.paused);
        assertEquals(2, q.count());
        assertEquals("错误二", q.offline(2).detail);
        assertEquals(CloudQueue.PENDING, q.offline(1).state);
        q.toggle();
        q.finish(jobs.get(2), null);
        q.finish(q.offline(1), null);
        assertFalse(q.busy());
        q.clearCompleted(q.snapshot());
        assertEquals(1, q.snapshot().size());
        assertEquals(CloudQueue.FAILED, q.offline(2).state);
    }

    @Test public void unknownSizeAndLargeTransfers() throws Exception {
        CloudQueue.Job job = new CloudQueue.Job(song(1), false);
        job.bytes = 3000000000L;
        assertEquals(-1, job.percent());
        job.total = 4000000000L;
        assertEquals(75, job.percent());
        job.bytes = 5000000000L;
        assertEquals(100, job.percent());
    }

    @Test public void failureDetailsHideStreamLinks() {
        assertTrue(CloudQueue.reason(new Exception("HTTP 404")).contains("原文件"));
        assertTrue(CloudQueue.reason(new Exception("ENOSPC")).contains("空间"));
        assertFalse(CloudQueue.reason(new Exception("failed https://example.org/x?token=secret")).contains("secret"));
    }
}
