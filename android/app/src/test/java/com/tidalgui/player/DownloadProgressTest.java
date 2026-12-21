package com.tidalgui.player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class DownloadProgressTest {
    private JSONObject item(String stage, long bytes, long total) throws Exception {
        return new JSONObject().put("id", stage).put("track", 12).put("state", "transferring")
                .put("title", "Fixture").put("stage", stage).put("bytes", bytes).put("total", total)
                .put("speedBps", 16384).put("quality", "BEST");
    }

    private List<DownloadTasks.Job> parse(JSONObject... rows) throws Exception {
        return RemoteTidal.parse(new JSONObject().put("jobs", new JSONArray(rows)));
    }

    @Test public void onlyTransfersCanHaveProgress() throws Exception {
        for (String stage : new String[]{"resolving", "remuxing", "tagging", "sidecars", "database", "indexing", "future"}) {
            List<DownloadTasks.Job> jobs = parse(item(stage, 50, 100));
            DownloadTasks.Job job = jobs.get(0);
            assertEquals(-1, DownloadProgress.downloadPercent(job));
            assertFalse(DownloadProgress.status(job, false).contains("%"));
            assertEquals(0, DownloadProgress.rates(null, jobs, 2000).download);
            assertEquals(0, DownloadProgress.rates(null, jobs, 2000).write);
        }
    }

    @Test public void unknownLengthAndLegacyTotals() throws Exception {
        List<DownloadTasks.Job> jobs = parse(item("downloading", 30, 0),item("uploading", 50, 100),
                item("uploading", 18500000, 18500000), item("", 125, 120), item("", 10, 40));
        assertEquals("下载中", DownloadProgress.status(jobs.get(0), false));
        assertEquals("写入音频 · 50%", DownloadProgress.status(jobs.get(1), false));
        assertEquals("正在保存文件", DownloadProgress.status(jobs.get(2), false));
        assertEquals("下载收尾中", DownloadProgress.status(jobs.get(3), false));
        assertEquals("下载中 · 25%", DownloadProgress.status(jobs.get(4), false));
        DownloadProgress.Rates rates = DownloadProgress.rates(new JSONObject().put("speedBps", 9999999), jobs, 0);
        assertEquals(32768, rates.download);
        assertEquals(16384, rates.write);
    }

    @Test public void splitRatesIncludeJobsOutsideVisiblePage() throws Exception {
        List<DownloadTasks.Job> jobs = parse(item("database", 100, 0));
        DownloadProgress.Rates rates = DownloadProgress.rates(
                new JSONObject().put("downloadBps", 40).put("writeBps", 80), jobs, 20);
        assertEquals(40, rates.download);
        assertEquals(80, rates.write);
    }

    @Test public void terminalStatesTakePrecedence() throws Exception {
        List<DownloadTasks.Job> jobs = parse(item("uploading", 40, 100).put("state", "failed"),
                item("indexing", 50, 100).put("state","complete"), item("downloading", 30, 100).put("state","queued"));
        assertEquals("下载失败", DownloadProgress.status(jobs.get(0), false));
        assertEquals("已完成", DownloadProgress.status(jobs.get(1), false));
        assertEquals("已暂停", DownloadProgress.status(jobs.get(2), true));
        assertEquals("排队中", DownloadProgress.status(jobs.get(2), false));
        for (DownloadTasks.Job job : jobs) assertEquals(-1, DownloadProgress.downloadPercent(job));
    }
}
