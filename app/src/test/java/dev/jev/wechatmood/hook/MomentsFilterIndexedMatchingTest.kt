package dev.jev.wechatmood.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsFilterIndexedMatchingTest {
    private val post = MomentsDbPost(
        snsId = "-123", userName = "wxid_a", authorName = "小王", createTimeSeconds = 100L,
        type = 3, sourceType = 0, text = "+1岁 #生日#", mediaUrls = emptyList(),
    )
    private val labels = MomentsContactLabelResolver.resolve(mapOf("wxid_a" to "7"), mapOf("7" to "朋友"))

    @Test fun indexedAndLiveMatchingAgreeOnAuthorsAndKeywordFields() {
        val live = livePost(post)
        val criteria = listOf(
            MomentsFilterCriteria(),
            MomentsFilterCriteria(authors = setOf("wxid_a"), query = "岁"),
            MomentsFilterCriteria(authors = setOf("wxid_b"), query = "岁"),
            MomentsFilterCriteria(query = " 小王 "),
            MomentsFilterCriteria(query = "WXID_A"),
            MomentsFilterCriteria(query = "-123"),
            MomentsFilterCriteria(query = "生日"),
            MomentsFilterCriteria(query = "午餐"),
        )

        criteria.forEach { filter ->
            assertEquals(filter.toString(), MomentsFilterLogic.matchesLivePost(live, filter, labels),
                MomentsFilterLogic.matches(post, filter, labels))
        }
        assertTrue(MomentsFilterLogic.matches(post, criteria[1], labels))
        assertFalse(MomentsFilterLogic.matches(post, criteria[2], labels))
        assertFalse(MomentsFilterLogic.matches(post, criteria.last(), labels))
    }

    @Test fun indexedMatchingCombinesEveryConstraintWithAnd() {
        val criteria = MomentsFilterCriteria(
            authors = setOf(" wxid_a "), interceptedOnly = true, dateFrom = 100_000L, dateTo = 100_000L,
            types = setOf(MomentsPostType.VIDEO), tags = setOf("生日"), query = "岁", labels = setOf("7"),
        )
        assertTrue(MomentsFilterLogic.matches(post, criteria, labels))
        val rejections = listOf(
            criteria.copy(authors = setOf("wxid_b")),
            criteria.copy(dateFrom = 100_001L),
            criteria.copy(dateTo = 99_999L),
            criteria.copy(types = setOf(MomentsPostType.TEXT)),
            criteria.copy(tags = setOf("旅行")),
            criteria.copy(query = "午餐"),
            criteria.copy(labels = setOf("8")),
        )
        rejections.forEach { assertFalse(it.toString(), MomentsFilterLogic.matches(post, it, labels)) }
        assertFalse(MomentsFilterLogic.matches(post.copy(sourceType = 1), criteria, labels))
        assertFalse(MomentsFilterLogic.matches(post, criteria))
        assertTrue(MomentsFilterLogic.matches(post, criteria.copy(labels = setOf("朋友")), labels))
    }

    @Test fun indexedMatcherAgreesWithPanelCountAcrossAllConstraints() {
        val index = MomentsDbIndex.build(
            listOf(
                MomentsDbIndex.Row("-123", "wxid_a", 100L, 3, 0, "+1岁 #生日#"),
                MomentsDbIndex.Row("-456", "wxid_b", 200L, 2, 1, "午餐 #美食#"),
                MomentsDbIndex.Row("-789", "wxid_a", -1L, 1, 1, "普通正文"),
                MomentsDbIndex.Row("-987", "wxid_c", 300L, 1, 1, "[拦截删除] +1岁"),
            ), contactNames = mapOf("wxid_a" to "小王", "wxid_b" to "Alice"),
        )
        val criteria = listOf(
            MomentsFilterCriteria(),
            MomentsFilterCriteria(query = "岁"),
            MomentsFilterCriteria(query = " 小王 "),
            MomentsFilterCriteria(query = "ALICE"),
            MomentsFilterCriteria(query = "WXID_A"),
            MomentsFilterCriteria(query = "-456"),
            MomentsFilterCriteria(query = "wxid_a 小王"),
            MomentsFilterCriteria(query = "http"),
            MomentsFilterCriteria(interceptedOnly = true),
            MomentsFilterCriteria(labels = setOf("7")),
            MomentsFilterCriteria(labels = setOf("朋友")),
            MomentsFilterCriteria(dateFrom = 0L, dateTo = 0L),
            MomentsFilterCriteria(dateFrom = 100_001L, dateTo = 200_000L),
            MomentsFilterCriteria(types = setOf(MomentsPostType.IMAGE)),
            MomentsFilterCriteria(tags = setOf("美食")),
            MomentsFilterCriteria(authors = setOf(" wxid_a "), query = "岁", interceptedOnly = true,
                dateFrom = 100_000L, dateTo = 100_000L, labels = setOf("7"), tags = setOf("生日"),
                types = setOf(MomentsPostType.VIDEO)),
        )

        criteria.forEach { filter ->
            assertEquals(filter.toString(), index.countMatches(filter, labels),
                index.posts.count { MomentsFilterLogic.matches(it, filter, labels) })
        }
        assertFalse(MomentsFilterLogic.matches(post, MomentsFilterCriteria(query = "wxid_a 小王")))
    }

    @Test fun candidateLookupKeepsOnlyCanonicalNonblankIdsFromTheCurrentRows() {
        val index = MomentsDbIndex.build(
            listOf(
                MomentsDbIndex.Row("-123", "wxid_a", 100L, 1, 1, "+1岁"),
                MomentsDbIndex.Row("-456", "wxid_b", 200L, 1, 1, "午餐"),
                MomentsDbIndex.Row("-789", "wxid_c", 300L, 1, 1, "旅行"),
                MomentsDbIndex.Row("", "wxid_d", 400L, 1, 1, "空 ID"),
            ),
        )
        val rows = sequenceOf(null, livePost(post).copy(snsId = " sns_table_-123 "),
            livePost(post), livePost(post).copy(snsId = ""), livePost(post).copy(snsId = "missing"))
        val matches = MomentsFilterLogic.indexedPostsForCandidates(rows, MomentsFilterCriteria(query = "岁"), index)

        assertEquals(setOf("-123"), matches?.keys)
        assertSame(index.posts.first(), matches?.get("-123"))
    }

    @Test fun candidateLookupDoesNotReadCandidatesWithoutAnIndexOrKeyword() {
        val candidates = sequence<MomentsFeedItem?> { error("Candidates must not be traversed") }
        val index = MomentsDbIndex.build(emptyList())

        assertNull(MomentsFilterLogic.indexedPostsForCandidates(candidates, MomentsFilterCriteria(query = "岁"), null))
        assertNull(MomentsFilterLogic.indexedPostsForCandidates(candidates, MomentsFilterCriteria(query = "  "), index))
    }

    @Test fun partialIndexResolvesKnownCandidatesAndLeavesMissingRowsToLiveFallback() {
        val index = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("-123", "wxid_a", 100L, 1, 1, "+1岁")),
            truncated = true, totalRowCount = 36_155,
        )
        val rows = listOf(livePost(post).copy(body = ""), livePost(post).copy(snsId = "-456", body = "+2岁"))
        val criteria = MomentsFilterCriteria(query = "岁")
        val matches = MomentsFilterLogic.indexedPostsForCandidates(rows.asSequence(), criteria, index)
        val mapping = MomentsFilterRecyclerMapping.create(0, rows.size, 0, rows, criteria,
            indexedPostsBySnsId = matches)

        assertEquals(setOf("-123"), matches?.keys)
        assertArrayEquals(intArrayOf(0, 1), mapping.filteredDataIndices)
    }

    @Test fun bindingUsesIndexedBodyAndRechecksWhenThePublishedSnapshotChanges() {
        val adapter = SourceAdapterFixture(listOf(
            MomentsSnsReflectionFixtures.snsInfoWithDescription("+1岁", byteArrayOf()),
        ))
        var index: MomentsDbIndex? = null
        val binding = FilterBinding(adapter, { MomentsFilterCriteria(query = "岁") }, {}, { index })

        assertEquals(1, binding.filteredCount(adapter.getItemCount()))
        index = MomentsDbIndex.build(listOf(MomentsDbIndex.Row("-123", "wxid_a", 100L, 1, 1, "+1岁")))
        assertEquals(1, binding.filteredCount(adapter.getItemCount()))
        assertEquals("sns_table_-123", binding.snapshot().filteredPosts.single().snsId)
        index = MomentsDbIndex.build(listOf(MomentsDbIndex.Row("-123", "wxid_a", 100L, 1, 1, "午餐")))
        assertEquals(0, binding.filteredCount(adapter.getItemCount()))
        index = null
        assertEquals(1, binding.filteredCount(adapter.getItemCount()))
    }

    @Test fun bindingDoesNotRequestTheIndexWithoutAKeyword() {
        val adapter = SourceAdapterFixture(listOf(MomentsSnsReflectionFixtures.contentOnlySnsInfo(byteArrayOf())))
        val binding = FilterBinding(adapter, { MomentsFilterCriteria() }, {}, { error("Index must not be requested") })

        assertEquals(1, binding.filteredCount(adapter.getItemCount()))
    }

    private fun livePost(indexed: MomentsDbPost): MomentsFeedItem = MomentsFeedItem(
        snsId = indexed.snsId, author = MomentsAuthor(indexed.userName, indexed.authorName), body = indexed.text,
        createdAt = indexed.createTimeSeconds * 1_000L, type = indexed.type,
        intercepted = indexed.intercepted, sourceType = indexed.sourceType, mediaUrls = indexed.mediaUrls,
    )

    private class SourceAdapterFixture(private val data: List<Any>) {
        fun getItemCount(): Int = data.size
    }
}
