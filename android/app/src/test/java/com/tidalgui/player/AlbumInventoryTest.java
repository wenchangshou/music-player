package com.tidalgui.player;

import org.junit.Test;
import static org.junit.Assert.*;

public class AlbumInventoryTest {
    @Test public void unknownTailIsNotComplete() {
        DownloadTasks.AlbumCheck a = new DownloadTasks.AlbumCheck();
        a.complete = a.total = 3;
        assertFalse(a.ok());
        a.expected = 4;
        assertFalse(a.ok());
        assertTrue(a.summary().contains("3/4"));
        a.expected = 3;
        assertTrue(a.ok());
        a.missingFiles.add("Finale");
        assertFalse(a.ok());
    }

    @Test public void mixedResultsDoNotAssumeAnExpiredSubscription() {
        String reason=AlbumInventory.diagnosis("仅返回试听片段 / 返回空地址");
        assertTrue(reason.contains("试听") && reason.contains("空地址") && reason.contains("原因未明"));
        assertEquals("文件校验未通过", AlbumInventory.diagnosis("FLAC 完整性校验失败"));
    }

    @Test public void differentErrorsAndTrackNumbers() {
        assertNotEquals(AlbumInventory.diagnosis("HTTP 403"), AlbumInventory.diagnosis("USER_BLOCKED"));
        assertFalse(AlbumInventory.diagnosis("曲目 140301 仅返回试听片段").contains("访问被拒"));
        assertTrue(AlbumInventory.diagnosis("各区账号均仅返回试听片段或无该曲目完整版版权").contains("未明"));
    }
}
