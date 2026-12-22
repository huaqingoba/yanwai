package dev.jev.wechatmood.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MomentsFilterRecyclerMappingTest {
    private val alice = MomentsAuthor("wx_alice", "Alice")
    private val bob = MomentsAuthor("wx_bob", "Bob")

    @Test
    fun noHeaderMapsOnlyMatchingDataAndKeepsFooterAtItsSourcePosition() {
        val data = listOf(
            MomentsFeedItem("one", bob, "Bob post", 100L),
            MomentsFeedItem("two", alice, "Alice post", 200L),
            MomentsFeedItem("three", bob, "Another Bob post", 300L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            headerCount = 0,
            dataCount = data.size,
            footerCount = 1,
            dataItems = data,
            criteria = MomentsFilterCriteria(authors = setOf(alice.id)),
        )

        assertArrayEquals(intArrayOf(1), mapping.filteredDataIndices)
        assertEquals(2, mapping.filteredTotal)
        assertEquals(1, mapping.sourcePosition(0))
        assertEquals(3, mapping.sourcePosition(1))
        assertEquals(2, mapping.sourcePosition(2))
        assertNull(mapping.dataIndex(3))
    }

    @Test
    fun headerAndFooterStayInPlaceAroundTheFilteredDataSegment() {
        val data = listOf(
            MomentsFeedItem("one", bob, "Bob post", 100L),
            MomentsFeedItem("two", alice, "Alice post", 200L),
            MomentsFeedItem("three", bob, "Another Bob post", 300L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            headerCount = 2,
            dataCount = data.size,
            footerCount = 2,
            dataItems = data,
            criteria = MomentsFilterCriteria(authors = setOf(alice.id)),
        )

        assertEquals(5, mapping.filteredTotal)
        assertEquals(0, mapping.sourcePosition(0))
        assertEquals(1, mapping.sourcePosition(1))
        assertEquals(3, mapping.sourcePosition(2))
        assertEquals(5, mapping.sourcePosition(3))
        assertEquals(6, mapping.sourcePosition(4))
        assertEquals(5, mapping.sourcePosition(5))
        assertNull(mapping.dataIndex(0))
        assertEquals(0, mapping.dataIndex(2))
        assertEquals(2, mapping.dataIndex(4))
        assertNull(mapping.dataIndex(5))
    }

    @Test
    fun inactiveMappingIsIdentityAndInvalidPositionsFallBackToIdentity() {
        val data = listOf(
            MomentsFeedItem("one", bob, "Bob post", 100L),
            MomentsFeedItem("two", alice, "Alice post", 200L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            headerCount = 1,
            dataCount = data.size,
            footerCount = 1,
            dataItems = data,
            criteria = MomentsFilterCriteria(),
        )

        assertArrayEquals(intArrayOf(0, 1), mapping.filteredDataIndices)
        assertEquals(4, mapping.filteredTotal)
        assertEquals(listOf(0, 1, 2, 3), (0 until mapping.filteredTotal).map(mapping::sourcePosition))
        assertEquals(-1, mapping.sourcePosition(-1))
        assertEquals(4, mapping.sourcePosition(4))
        assertNull(mapping.dataIndex(3))
    }

    @Test fun indexedBodyKeepsKeywordMatchesWhenLiveDescriptionIsEmpty() {
        val rows = listOf(MomentsFeedItem("sns_table_-123", MomentsAuthor("wxid_a"), "", 0L))
        val mapping = MomentsFilterRecyclerMapping.create(
            1, rows.size, 2, rows, MomentsFilterCriteria(query = "岁"),
            indexedPostsBySnsId = mapOf("-123" to birthdayPost()),
        )

        assertArrayEquals(intArrayOf(0), mapping.filteredDataIndices)
        assertEquals(4, mapping.filteredTotal)
        assertEquals(listOf(0, 1, 2, 3), (0 until mapping.filteredTotal).map(mapping::sourcePosition))
    }

    @Test fun decodedLiveBodyKeepsKeywordMatchesWithoutAnIndex() {
        val body = "+1岁".toByteArray(Charsets.UTF_8)
        val content = byteArrayOf(0, 0, 0, 0, 0x2a, body.size.toByte()) + body
        val post = MomentsSnsReflection.extract(MomentsSnsReflectionFixtures.contentOnlySnsInfo(content))
        val mapping = MomentsFilterRecyclerMapping.create(
            0, 1, 0, listOf(post), MomentsFilterCriteria(query = "岁"),
        )

        assertArrayEquals(intArrayOf(0), mapping.filteredDataIndices)
        assertEquals(1, mapping.filteredTotal)
    }

    @Test fun indexedKeywordMismatchIsExcludedEvenWhenLiveDescriptionMatches() {
        val rows = listOf(MomentsFeedItem("sns_table_-123", MomentsAuthor("wxid_a"), "午餐", 0L))
        val mapping = MomentsFilterRecyclerMapping.create(
            0, rows.size, 0, rows, MomentsFilterCriteria(query = "午餐"),
            indexedPostsBySnsId = mapOf("-123" to birthdayPost()),
        )

        assertArrayEquals(intArrayOf(), mapping.filteredDataIndices)
    }

    @Test fun indexedContactNameCanMatchWhenLiveNameIsOnlyAWxid() {
        val rows = listOf(MomentsFeedItem("sns_table_-123", MomentsAuthor("wxid_a"), "wxid_a", 0L))
        val mapping = MomentsFilterRecyclerMapping.create(
            0, rows.size, 0, rows, MomentsFilterCriteria(query = "小王"),
            indexedPostsBySnsId = mapOf("-123" to birthdayPost()),
        )

        assertArrayEquals(intArrayOf(0), mapping.filteredDataIndices)
    }

    @Test fun missingIndexEntryFallsBackToLiveBody() {
        val rows = listOf(MomentsFeedItem("sns_table_-456", alice, "+1岁", 0L))
        val mapping = MomentsFilterRecyclerMapping.create(
            0, rows.size, 0, rows, MomentsFilterCriteria(query = "岁"),
            indexedPostsBySnsId = mapOf("-123" to birthdayPost()),
        )

        assertArrayEquals(intArrayOf(0), mapping.filteredDataIndices)
    }

    @Test fun mediaUrlAloneDoesNotPassIndexedKeywordVerification() {
        val rows = listOf(MomentsFeedItem("sns_table_-123", MomentsAuthor("wxid_a"), "http", 0L))
        val indexed = birthdayPost().copy(mediaUrls = listOf("https://example.com/birthday.jpg"))
        val mapping = MomentsFilterRecyclerMapping.create(
            0, rows.size, 0, rows, MomentsFilterCriteria(query = "http"),
            indexedPostsBySnsId = mapOf("-123" to indexed),
        )

        assertArrayEquals(intArrayOf(), mapping.filteredDataIndices)
    }

    @Test fun criteriaWithoutAKeywordKeepUsingLiveMetadata() {
        val rows = listOf(MomentsFeedItem("sns_table_-123", alice, "正文", 100L, type = 3))
        val mapping = MomentsFilterRecyclerMapping.create(
            0, rows.size, 0, rows, MomentsFilterCriteria(authors = setOf(alice.id), types = setOf(MomentsPostType.VIDEO)),
            indexedPostsBySnsId = mapOf("-123" to birthdayPost()),
        )

        assertArrayEquals(intArrayOf(0), mapping.filteredDataIndices)
    }

    @Test fun indexedMatchesKeepTheSourceTimelineOrder() {
        val rows = listOf(
            MomentsFeedItem("sns_table_-3", alice, "", 3_000L),
            MomentsFeedItem("sns_table_-2", alice, "", 2_000L),
            MomentsFeedItem("sns_table_-1", alice, "", 1_000L),
        )
        val indexed = mapOf(
            "-1" to birthdayPost().copy(snsId = "-1", createTimeSeconds = 1L),
            "-2" to birthdayPost().copy(snsId = "-2", createTimeSeconds = 2L, text = "午餐"),
            "-3" to birthdayPost().copy(snsId = "-3", createTimeSeconds = 3L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            0, rows.size, 0, rows, MomentsFilterCriteria(query = "岁"), indexedPostsBySnsId = indexed,
        )

        assertArrayEquals(intArrayOf(0, 2), mapping.filteredDataIndices)
        assertEquals(listOf("sns_table_-3", "sns_table_-1"),
            mapping.filteredDataIndices.map { rows[it].snsId })
    }

    private fun birthdayPost(): MomentsDbPost = MomentsDbPost(
        snsId = "-123", userName = "wxid_a", authorName = "小王", createTimeSeconds = 100L,
        type = 1, sourceType = 1, text = "+1岁", mediaUrls = emptyList(),
    )
}
