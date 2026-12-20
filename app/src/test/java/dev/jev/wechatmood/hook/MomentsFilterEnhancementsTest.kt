package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsFilterEnhancementsTest {
    private val alice = MomentsAuthor("wx_alice", "Alice")
    private val bob = MomentsAuthor("wx_bob", "Bob")

    @Test
    fun interceptedOnlyCombinesWithAuthorSelectionAndKeepsDefaultCompatibility() {
        val records = listOf(
            SavedMoment("normal", alice, 100L, "正文", false),
            SavedMoment("intercepted", alice, 200L, "保留", true),
            SavedMoment("source-zero", bob, 300L, "保留", false, sourceType = 0),
        )

        assertEquals(listOf("source-zero", "intercepted", "normal"),
            MomentsFilterLogic.filterMoments(records, emptySet(), "").map { it.snsId })
        assertEquals(listOf("source-zero", "intercepted"),
            MomentsFilterLogic.filterMoments(records, emptySet(), "", interceptedOnly = true).map { it.snsId })
        assertEquals(listOf("intercepted"),
            MomentsFilterLogic.filterMoments(records, setOf(alice.id), "", interceptedOnly = true).map { it.snsId })
    }

    @Test
    fun unresolvedAuthorHintAppearsOnlyWithoutAuthorSelection() {
        assertTrue(MomentsFilterLogic.shouldShowUnresolvedAuthorHint(3, emptySet()))
        assertFalse(MomentsFilterLogic.shouldShowUnresolvedAuthorHint(3, setOf(alice.id)))
        assertFalse(MomentsFilterLogic.shouldShowUnresolvedAuthorHint(0, emptySet()))
    }

    @Test
    fun liveFilterCombinesAuthorAndInterceptedOnlyWithoutChangingUnknownRows() {
        assertTrue(MomentsFilterLogic.matchesLiveFilter(null, false, setOf(alice.id), false))
        assertTrue(MomentsFilterLogic.matchesLiveFilter(alice.id, true, setOf(alice.id), true))
        assertFalse(MomentsFilterLogic.matchesLiveFilter(bob.id, true, setOf(alice.id), true))
        assertFalse(MomentsFilterLogic.matchesLiveFilter(alice.id, false, setOf(alice.id), true))
    }

    @Test
    fun feedItemCacheReusesResultsUntilCleared() {
        val item = Any()
        val expected = MomentsFeedItem("sns-1", alice, "body", 1L)
        var extractionCount = 0
        val cache = MomentsFeedItemCache {
            extractionCount++
            expected
        }

        assertSame(expected, cache.get(item))
        assertSame(expected, cache.get(item))
        assertEquals(1, extractionCount)
        cache.clear()
        assertSame(expected, cache.get(item))
        assertEquals(2, extractionCount)
    }

    @Test
    fun interceptedDetectionUsesSourceTypeOrReadableMarker() {
        assertTrue(MomentsFilterLogic.isIntercepted(0, emptyList()))
        assertTrue(MomentsFilterLogic.isIntercepted(null, listOf("[拦截删除]")))
        assertFalse(MomentsFilterLogic.isIntercepted(1, listOf("ordinary content")))
    }
}
