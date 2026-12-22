package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MomentsExportMediaSummaryTest {
    @Test fun failedMediaInfoTakesPriority() {
        assertEquals("媒体信息读取失败", MomentsExportMediaSummary.summary(true, 3, 2, "图1", true))
    }

    @Test fun loadedWithoutMediaShowsNoMedia() {
        assertEquals("无媒体", MomentsExportMediaSummary.summary(true, 0, 0, "图1", false))
    }

    @Test fun loadedMediaListsOnlyPositiveImageAndVideoCounts() {
        assertEquals("图3", MomentsExportMediaSummary.summary(true, 3, 0, "", false))
        assertEquals("视频2", MomentsExportMediaSummary.summary(true, 0, 2, "", false))
        val both = MomentsExportMediaSummary.summary(true, 3, 1, "", false)
        assertEquals("图3  ·  视频1", both)
        assertFalse(both.contains("图0"))
        assertFalse(both.contains("视频0"))
    }

    @Test fun unloadedMediaKeepsNonBlankFallback() {
        assertEquals("图7  ·  视频1", MomentsExportMediaSummary.summary(false, 0, 0, "图7  ·  视频1", false))
    }

    @Test fun unloadedMediaWithoutFallbackShowsReadingState() {
        assertEquals("媒体读取中…", MomentsExportMediaSummary.summary(false, 0, 0, "", false))
    }
}
