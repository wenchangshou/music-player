package com.tidalgui.player;

import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class DownloadHistoryTest {
    @Test public void persistsAttemptsAfterRestart() throws Exception {
        DownloadHistory first = new DownloadHistory();
        first.start();
        first.note("传输","HTTP 403",120,500);
        first.note("任务","暂停",120,500);
        JSONObject saved = first.appendTo(new JSONObject());
        DownloadHistory next = new DownloadHistory();
        next.restore(new JSONObject(saved.toString()));
        next.start();
        next.note("任务","完成",500,500);
        JSONObject current = next.appendTo(new JSONObject());
        assertEquals(2,current.getInt("historySerial"));
        assertEquals(1,saved.getJSONArray("history").length());
        String text=DownloadHistory.format(current);
        assertTrue(text.contains("HTTP 403") && text.contains("暂停") && text.contains("120/500 B"));
        assertTrue(text.indexOf("第 2 次")<text.indexOf("第 1 次"));
    }
    @Test public void boundedAndNoInventedHistory() throws Exception {
        DownloadHistory h=new DownloadHistory();
        h.restore(new JSONObject().put("attempts",25));
        assertEquals(0,h.appendTo(new JSONObject()).getJSONArray("history").length());
        for(int i=0;i<66;i++) h.start();
        for(int i=0;i<70;i++) h.note("传输","HTTP 403",i,100);
        org.json.JSONArray a=h.appendTo(new JSONObject()).getJSONArray("history");
        assertEquals(64,a.length());
        assertEquals(64,a.getJSONObject(63).getJSONArray("events").length());
        assertTrue(a.getJSONObject(63).getBoolean("truncated"));
    }
}
