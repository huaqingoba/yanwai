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
            setOf(MomentsPostType.VIDEO), setOf("美食"), "晚餐", setOf("1"))
        val stored = MomentsFilterCriteriaCodec.encode(criteria, MomentsFilterState.KEY_LIVE_AUTHORS,
            MomentsFilterState.KEY_LIVE_INTERCEPTED_ONLY)
        assertTrue(stored[MomentsFilterState.KEY_DATE_FROM] is Long)
        assertEquals(setOf("VIDEO"), stored[MomentsFilterState.KEY_TYPES])
        assertEquals(setOf("1"), stored[MomentsFilterState.KEY_CONTACT_LABELS])
        assertEquals(criteria, MomentsFilterCriteriaCodec.decode(stored, MomentsFilterState.KEY_LIVE_AUTHORS,
            MomentsFilterState.KEY_LIVE_INTERCEPTED_ONLY))

        val post = SavedMoment("match", alice, 150L, "晚餐 #美食#", true, type = 3)
        val contactLabels = MomentsContactLabelResolver.resolve(mapOf(alice.id to "1"), mapOf("1" to "朋友"))
        assertTrue(MomentsFilterLogic.matches(post, criteria, contactLabels))
        assertFalse(MomentsFilterLogic.matches(post.copy(author = bob), criteria, contactLabels))
        assertFalse(MomentsFilterLogic.matches(post.copy(createdAt = 201L), criteria, contactLabels))
        assertFalse(MomentsFilterLogic.matches(post.copy(body = "午餐 #电影#"), criteria, contactLabels))
    }

    @Test fun liveContactLabelsUseAuthorMembershipAndAnySelectedLabel() {
        val contactLabels = MomentsContactLabelResolver.resolve(
            mapOf(alice.id to "1,2", bob.id to "2", "wx_carol" to "3"),
            mapOf("1" to "家人", "2" to "同事", "3" to "朋友"),
        )
        val alicePost = MomentsFeedItem("alice-post", alice, "正文", 100L)
        val bobPost = MomentsFeedItem("bob-post", bob, "正文", 100L)
        val carolPost = MomentsFeedItem("carol-post", MomentsAuthor("wx_carol", "Carol"), "正文", 100L)
        val coworkers = MomentsFilterCriteria(labels = setOf("2"))
        val familyOrFriends = MomentsFilterCriteria(labels = setOf("1", "3"))

        assertTrue(MomentsFilterLogic.matchesLivePost(alicePost, coworkers, contactLabels))
        assertTrue(MomentsFilterLogic.matchesLivePost(bobPost, coworkers, contactLabels))
        assertTrue(MomentsFilterLogic.matchesLivePost(alicePost, familyOrFriends, contactLabels))
        assertTrue(MomentsFilterLogic.matchesLivePost(carolPost, familyOrFriends, contactLabels))
        assertFalse(MomentsFilterLogic.matchesLivePost(bobPost, familyOrFriends, contactLabels))
        assertFalse(MomentsFilterLogic.matchesLivePost(alicePost, familyOrFriends))
        assertFalse(MomentsFilterLogic.matchesLivePost(
            MomentsFeedItem("unknown", MomentsAuthor("wx_unknown", "Unknown"), "正文", 100L), familyOrFriends, contactLabels,
        ))
        assertFalse(MomentsFilterLogic.matchesLivePost(
            alicePost, coworkers.copy(authors = setOf(bob.id)), contactLabels,
        ))
        assertEquals(setOf(alice.id, bob.id), MomentsContactLabelResolver.wxidsForLabels(contactLabels, setOf("2")))
        assertEquals(setOf(alice.id, bob.id), MomentsContactLabelResolver.wxidsForLabels(contactLabels, setOf("同事")))
    }

    @Test fun contactLabelIdsResolveNamesAndFallBackToIdsWhenTheLabelTableIsMissing() {
        assertEquals(setOf("1", "2"), MomentsContactLabelResolver.parseIds("1, 2,,1"))
        data class ContactLabelStub(val fieldLabelId: Int, val fieldLabelName: String)
        val contactLabelRows = listOf(
            ContactLabelStub(1, " 家人 "), ContactLabelStub(2, "同事"), ContactLabelStub(3, "空标签"),
        )
        val parsedNames = contactLabelRows.mapNotNull { row ->
            MomentsContactLabelResolver.parseLabel(row.fieldLabelId, row.fieldLabelName)
        }.toMap()
        assertEquals(mapOf("1" to "家人", "2" to "同事", "3" to "空标签"), parsedNames)
        assertEquals(null, MomentsContactLabelResolver.parseLabel(null, "空 ID"))
        assertEquals(setOf("1"), MomentsFilterCriteria(labels = setOf(" 1 ", "  ")).normalized().labels)
        val named = MomentsContactLabelResolver.resolve(
            mapOf(alice.id to "1,2", bob.id to "2"), parsedNames,
        )
        assertEquals(setOf("家人", "同事"), named.labelsByAuthor[alice.id])
        assertEquals(2, named.labels.single { it.id == "2" }.contactCount)
        assertEquals(0, named.labels.single { it.id == "3" }.contactCount)
        assertFalse(named.usedIdFallback)
        assertTrue(MomentsFilterLogic.matchesLivePost(
            MomentsFeedItem("alice", alice, "正文", 100L), MomentsFilterCriteria(labels = setOf("1")), named,
        ))

        val fallback = MomentsContactLabelResolver.resolve(mapOf(alice.id to "9,10"), emptyMap())
        assertEquals(setOf("9", "10"), fallback.labelsByAuthor[alice.id])
        assertTrue(fallback.usedIdFallback)
    }

    @Test fun allLabelSelectionUsesIdsAndEmptySelectionMeansNoFilter() {
        val contactLabels = MomentsContactLabelResolver.resolve(
            mapOf(alice.id to "1,2", bob.id to "2"), mapOf("1" to "家人", "2" to "同事"),
        )
        val allLabels = MomentsContactLabelResolver.allLabelIds(contactLabels)
        assertEquals(setOf("1", "2"), allLabels)
        assertEquals(setOf(alice.id, bob.id), MomentsContactLabelResolver.wxidsForLabels(contactLabels, allLabels))
        assertFalse(MomentsFilterCriteria().copy(labels = emptySet()).isActive)
        assertTrue(MomentsFilterLogic.matchesLivePost(
            MomentsFeedItem("bob", bob, "正文", 100L), MomentsFilterCriteria(), contactLabels,
        ))
        assertFalse(MomentsFilterLogic.matchesLivePost(
            MomentsFeedItem("bob", bob, "正文", 100L), MomentsFilterCriteria(labels = setOf("1")), contactLabels,
        ))
    }

    @Test fun labelSqlRewriteAddsUsernamePredicateOnlyToTheTargetQuery() {
        val expected = "SELECT rowid, * FROM SnsInfo WHERE ((SnsInfo.sourceType & 2) <> 0) AND " +
            "(SnsInfo.userName IN ('wx_alice','wx_o''hare')) ORDER BY SnsInfo.createTime DESC LIMIT 1000"
        assertEquals(expected, MomentsContactLabelSql.rewrite(
            MomentsContactLabelSql.TARGET_QUERY,
            setOf("1"),
            setOf("wx_o'hare", "wx_alice", "wx_alice"),
        ))
        assertEquals(
            MomentsContactLabelSql.TARGET_QUERY,
            MomentsContactLabelSql.rewrite(MomentsContactLabelSql.TARGET_QUERY, emptySet(), setOf("wx_alice")),
        )
        val otherQuery = MomentsContactLabelSql.TARGET_QUERY.replace("LIMIT 10 OFFSET 0", "LIMIT 20 OFFSET 0")
        assertEquals(otherQuery, MomentsContactLabelSql.rewrite(otherQuery, setOf("1"), setOf("wx_alice")))
        assertTrue(MomentsContactLabelSql.rewrite(
            MomentsContactLabelSql.TARGET_QUERY, setOf("1"), emptySet(),
        ).contains("AND (0)"))
    }

    @Test fun labelTableColumnProbeSupportsCommonWeChatNames() {
        assertEquals("labelID" to "labelName", MomentsContactLabelResolver.idAndNameColumns(
            listOf("labelID", "labelName", "userName"),
        ))
        assertEquals(null, MomentsContactLabelResolver.idAndNameColumns(listOf("username", "contactLabelIds")))
    }

    @Test fun recyclerPositionMapFiltersDataRowsByCriteria() {
        val rows = listOf(
            null,
            MomentsFeedItem("bob", bob, "Dinner #travel#", 150L, type = 3, intercepted = true),
            MomentsFeedItem("alice", alice, "Dinner #travel#", 150L, type = 3, intercepted = true),
            null,
        )
        val all = MomentsFilterRecyclerMapping.create(0, rows.size, 0, rows, MomentsFilterCriteria())
        assertArrayEquals(intArrayOf(0, 1, 2, 3), all.filteredDataIndices)

        val criteria = MomentsFilterCriteria(
            authors = setOf(alice.id),
            interceptedOnly = true,
            dateFrom = 100L,
            dateTo = 200L,
            types = setOf(MomentsPostType.VIDEO),
            tags = setOf("travel"),
            query = "dinner",
        )
        val mapped = MomentsFilterRecyclerMapping.create(0, rows.size, 0, rows, criteria)
        assertArrayEquals(intArrayOf(2), mapped.filteredDataIndices)
        assertEquals(1, mapped.filteredTotal)
        assertEquals(2, mapped.sourcePosition(0))
    }
}
