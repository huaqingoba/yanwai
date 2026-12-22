package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MomentsExportNamingTest {
    @Test fun canonicalSnsIdsRemoveOnlyTheExactPrefixAndWhitespace() {
        assertEquals("-3384687620587965896", MomentsSnsId.canonical("  sns_table_-3384687620587965896 \n"))
        assertEquals("42", MomentsSnsId.canonical("42"))
        assertEquals("other_42", MomentsSnsId.canonical(" other_42 "))
        assertEquals("SNS_TABLE_42", MomentsSnsId.canonical("SNS_TABLE_42"))
        assertEquals("sns_table_42", MomentsSnsId.canonical("sns_table_sns_table_42"))
        assertEquals("", MomentsSnsId.canonical(" sns_table_  "))
    }

    @Test fun canonicalIdentityAndDirectoryAreStableAcrossLoadedAndIndexedIds() {
        val moment = SavedMoment("-3384687620587965896", MomentsAuthor("wxid_123", "小王"), 1234L, "正文", false)
        val prefixed = moment.copy(snsId = " sns_table_${moment.snsId} ")
        assertEquals(moment.snsId, MomentsExportNaming.exportIdentity(prefixed))
        assertEquals(MomentsExportNaming.exportIdentity(moment), MomentsExportNaming.exportIdentity(prefixed))
        assertEquals(MomentsExportNaming.stableMomentId(moment), MomentsExportNaming.stableMomentId(prefixed))
        assertEquals(MomentsExportNaming.momentDirectoryName(moment), MomentsExportNaming.momentDirectoryName(prefixed))
        assertEquals(MomentsExportNaming.exportIdentity(moment.copy(snsId = "")),
            MomentsExportNaming.exportIdentity(moment.copy(snsId = " sns_table_ ")))
    }

    @Test fun sanitizesChineseNamesAndKeepsDirectorySegmentsBounded() {
        val name = MomentsExportNaming.safeSegment("张三/韩梅?*\n朋友圈", 80)
        assertEquals("张三韩梅朋友圈", name)
        assertTrue(MomentsExportNaming.safeSegment("长".repeat(100), 80).length <= 80)
        assertEquals("小王_wxid_123", MomentsExportNaming.authorDirectoryName("小王", "wxid_123"))
    }

    @Test fun authorFolderFallsBackToIdWhenNicknameIsEmpty() {
        assertEquals("wxid_123", MomentsExportNaming.authorDirectoryName("", "wxid_123"))
        assertEquals("昵称", MomentsExportNaming.authorDirectoryName("昵称", ""))
    }

    @Test fun momentFolderUsesShanghaiDateAndStablePostSuffix() {
        val timestamp = Instant.parse("2026-12-20T00:43:00Z").toEpochMilli()
        val moment = SavedMoment("sns_table_-1234567890", MomentsAuthor("wxid_123", "小王"), timestamp, "正文", false)
        assertEquals("2026-12-20 08:43:00", MomentsExportNaming.dateTimeText(timestamp))
        assertTrue(MomentsExportNaming.momentDirectoryName(moment).startsWith("2026-12-20_08-43_小王_wxid_123_"))
        assertTrue(MomentsExportNaming.momentDirectoryName(moment).length <= 80)
    }

    @Test fun repeatedDirectoryNamesReceiveCaseInsensitiveSuffixes() {
        assertEquals("post", MomentsExportNaming.uniqueDirectoryName("post", listOf("other")))
        assertEquals("post_3", MomentsExportNaming.uniqueDirectoryName("post", listOf("POST", "post_2")))
    }

    @Test fun blankSnsIdUsesStableContentIdentity() {
        val moment = SavedMoment("", MomentsAuthor("wxid_123", "小王"), 1234L, "正文", false)
        assertEquals(MomentsExportNaming.exportIdentity(moment), MomentsExportNaming.exportIdentity(moment.copy()))
        assertTrue(MomentsExportNaming.exportIdentity(moment).startsWith("fallback-"))
        assertFalse(MomentsExportNaming.exportIdentity(moment) == MomentsExportNaming.exportIdentity(moment.copy(body = "其他正文")))
    }

    @Test fun extractsTextUrlsAndClassifiesMediaLinks() {
        val urls = MomentsExportNaming.extractUrls("看这里 https://example.com/path?q=1。 图片 https://mmsns.qpic.cn/a/b.jpg?wx_fmt=jpeg")
        assertEquals(2, urls.size)
        assertEquals("https://example.com/path?q=1", urls[0])
        assertEquals(MediaKind.IMAGE, MomentsExportNaming.mediaKind(urls[1]))
        assertEquals(MediaKind.VIDEO, MomentsExportNaming.mediaKind("https://mpvideo.qpic.cn/abc?id=12345678"))
        listOf("mov", "m4v", "3gp", "webm").forEach { extension ->
            assertEquals(MediaKind.VIDEO, MomentsExportNaming.mediaKind("https://example.com/video.$extension"))
        }
        assertEquals(null, MomentsExportNaming.mediaKind("https://example.com/about"))
        assertEquals(null, MomentsExportNaming.mediaKind("https://example.com/video-guide"))
    }

    @Test fun identifiesMediaExtensionsByMagicBytes() {
        assertEquals("jpg", MomentsExportNaming.mediaExtension(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())))
        assertEquals("png", MomentsExportNaming.mediaExtension(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)))
        assertEquals("mp4", MomentsExportNaming.mediaExtension("0000ftypisom".toByteArray(Charsets.US_ASCII)))
        assertFalse(MomentsExportNaming.mediaExtension(byteArrayOf(1, 2, 3)) != null)
    }

    @Test fun recyclerMappingRetainsNonPostRowsWhileFilteringAuthors() {
        assertEquals(listOf(0, 1, 3), MomentsFilterLogic.filteredPositions(listOf(null, "alice", "bob", null), setOf("alice")))
        assertEquals(listOf(0, 1, 2), MomentsFilterLogic.filteredPositions(listOf(null, "alice", "bob"), emptySet()))
    }

    @Test fun timelineSelectionPrefersAnAdapterWithLoadedRows() {
        assertEquals(1, MomentsTimelineSelection.choose(listOf(
            MomentsTimelineCandidate(false, 0), MomentsTimelineCandidate(true, 8), MomentsTimelineCandidate(true, 2),
        ), hasLegacyList = false))
        assertEquals(null, MomentsTimelineSelection.choose(listOf(MomentsTimelineCandidate(false, 0)), hasLegacyList = true))
        assertEquals(null, MomentsTimelineSelection.choose(listOf(MomentsTimelineCandidate(true, 0)), hasLegacyList = true))
    }

    @Test fun replacedRecyclerAdapterIsDetectedAndObserverFailureIsExplicit() {
        val original = Any()
        assertFalse(MomentsTimelineSelection.adapterChanged(original, original))
        assertTrue(MomentsTimelineSelection.adapterChanged(original, Any()))
        assertFalse(MomentsTimelineSelection.adapterChanged(original, null))
        assertTrue(MomentsTimelineSelection.attachmentLog("Adapter", 3).contains("mode=hooked"))
    }
}
