package dev.jev.wechatmood.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveChangeHistoryTest {
    @Test fun firstObservationCreatesBaselineAndLaterFactChangesAreSummarized() {
        val initial = ArchiveChangeHistory.observe(null, listOf(
            ArchiveFact("偏好", "喜欢清淡饮食"), ArchiveFact("计划", "周末见面"),
            ArchiveFact("地点", "常去公园"),
        ), at = 100)
        assertTrue(initial.records.isEmpty())

        val updated = ArchiveChangeHistory.observe(initial, listOf(
            ArchiveFact("偏好", "喜欢清淡饮食"), ArchiveFact("计划", "下周见面"), ArchiveFact("工作", "开始新项目"),
        ), at = 200)
        assertEquals(1, updated.records.size)
        assertEquals(200L, updated.records.single().at)
        val changes = updated.records.single().changes.associateBy { it.kind }
        assertEquals(setOf(ArchiveChangeKind.ADDED, ArchiveChangeKind.MODIFIED, ArchiveChangeKind.REMOVED), changes.keys)
        assertEquals("开始新项目", changes.getValue(ArchiveChangeKind.ADDED).after)
        assertEquals("周末见面", changes.getValue(ArchiveChangeKind.MODIFIED).before)
        assertEquals("下周见面", changes.getValue(ArchiveChangeKind.MODIFIED).after)
        assertEquals("常去公园", changes.getValue(ArchiveChangeKind.REMOVED).before)
    }

    @Test fun historyJsonRoundTripsAndRetainsOnlyTheMostRecentTenRecords() {
        var snapshot = ArchiveChangeHistory.observe(null, listOf(ArchiveFact("状态", "状态 0")), 1)
        repeat(12) { index ->
            snapshot = ArchiveChangeHistory.observe(snapshot,
                listOf(ArchiveFact("状态", "状态 ${index + 1}", updatedAt = index + 2L)), index + 2L)
        }

        val decoded = ArchiveChangeHistory.decode(ArchiveChangeHistory.encode(snapshot))
        assertEquals(snapshot.facts, decoded?.facts)
        assertEquals(ArchiveChangeHistory.MAX_RECORDS_PER_CONTACT, decoded?.records?.size)
        assertEquals(4L, decoded?.records?.first()?.at)
        assertEquals(13L, decoded?.records?.last()?.at)
        assertNull(ArchiveChangeHistory.decode("not-json"))
    }

    @Test fun favoriteKeysAreJsonEncodedWithoutLosingSpecialCharacters() {
        val favorites = setOf("book.abc/一", "book.quote\"\n")
        assertEquals(favorites, ArchiveLocalStateCodec.decodeFavorites(ArchiveLocalStateCodec.encodeFavorites(favorites)))
        assertTrue(ArchiveLocalStateCodec.decodeFavorites("broken").isEmpty())
        assertFalse(ArchiveLocalStateCodec.decodeFavorites(ArchiveLocalStateCodec.encodeFavorites(favorites)).contains("other"))
    }
}
