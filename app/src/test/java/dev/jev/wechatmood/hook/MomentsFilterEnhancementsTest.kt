package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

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

    @Test fun filterDatesUseShanghaiInclusiveDayBounds() {
        val now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            clear(); set(2026, Calendar.NOVEMBER, 21, 13, 14, 15); set(Calendar.MILLISECOND, 987)
        }.timeInMillis
        val start = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
            clear(); set(2026, Calendar.NOVEMBER, 21, 0, 0, 0)
        }.timeInMillis
        assertEquals(start, MomentsFilterDates.startOfDay(now))
        assertEquals(start + 86_399_999L, MomentsFilterDates.endOfDay(now))
        assertEquals(start - 6 * 86_400_000L, MomentsFilterDates.recentDays(now, 7).first)
    }

    @Test fun postTypesAndTagsHaveStableRules() {
        assertEquals(MomentsPostType.VIDEO, MomentsPostType.classify("", type = 3))
        assertEquals(MomentsPostType.IMAGE, MomentsPostType.classify("", type = 2))
        assertEquals(MomentsPostType.LINK, MomentsPostType.classify("body", type = 5))
        assertEquals(MomentsPostType.TEXT, MomentsPostType.classify("plain text"))
        assertEquals(setOf("旅行", "美食"), MomentsFilterTags.extract("#旅行# 周末 #美食"))
        assertTrue(MomentsFilterTags.extract("ordinary body").isEmpty())
    }

    @Test fun dateFromAndDateToCanBeAppliedSeparately() {
        val posts = listOf(SavedMoment("early", alice, 9L, "", false), SavedMoment("start", alice, 10L, "", false),
            SavedMoment("end", alice, 20L, "", false), SavedMoment("late", alice, 21L, "", false))
        assertEquals(listOf("late", "end", "start"),
            MomentsFilterLogic.filterMoments(posts, MomentsFilterCriteria(dateFrom = 10L)).map { it.snsId })
        assertEquals(listOf("end", "start", "early"),
            MomentsFilterLogic.filterMoments(posts, MomentsFilterCriteria(dateTo = 20L)).map { it.snsId })
    }

    @Test fun criteriaCodecRestoresTypedValuesAndAllDimensionsUseAnd() {
        val criteria = MomentsFilterCriteria(setOf(alice.id), true, 100L, 200L,
            setOf(MomentsPostType.VIDEO), setOf("美食"), "晚餐")
        val stored = MomentsFilterCriteriaCodec.encode(criteria, MomentsFilterState.KEY_LIVE_AUTHORS,
            MomentsFilterState.KEY_LIVE_INTERCEPTED_ONLY)
        assertTrue(stored[MomentsFilterState.KEY_DATE_FROM] is Long)
        assertEquals(setOf("VIDEO"), stored[MomentsFilterState.KEY_TYPES])
        assertEquals(criteria, MomentsFilterCriteriaCodec.decode(stored, MomentsFilterState.KEY_LIVE_AUTHORS,
            MomentsFilterState.KEY_LIVE_INTERCEPTED_ONLY))

        val post = SavedMoment("match", alice, 150L, "晚餐 #美食#", true, type = 3)
        assertTrue(MomentsFilterLogic.matches(post, criteria))
        assertFalse(MomentsFilterLogic.matches(post.copy(author = bob), criteria))
        assertFalse(MomentsFilterLogic.matches(post.copy(createdAt = 201L), criteria))
        assertFalse(MomentsFilterLogic.matches(post.copy(body = "午餐 #电影#"), criteria))
    }

    @Test fun recyclerPositionMapAppliesCriteriaAndKeepsNonPostRows() {
        val rows = listOf(
            null,
            MomentsFeedItem("bob", bob, "Dinner #travel#", 150L, type = 3, intercepted = true),
            MomentsFeedItem("alice", alice, "Dinner #travel#", 150L, type = 3, intercepted = true),
            null,
        )
        val all = MomentsFilterPositionMap.create(rows, MomentsFilterCriteria())
        assertArrayEquals(intArrayOf(0, 1, 2, 3), all)

        val criteria = MomentsFilterCriteria(
            authors = setOf(alice.id),
            interceptedOnly = true,
            dateFrom = 100L,
            dateTo = 200L,
            types = setOf(MomentsPostType.VIDEO),
            tags = setOf("travel"),
            query = "dinner",
        )
        val mapped = MomentsFilterPositionMap.create(rows, criteria)
        assertArrayEquals(intArrayOf(0, 2, 3), mapped)
        assertEquals(2, MomentsFilterPositionMap.sourcePosition(mapped, 1))
    }
}
