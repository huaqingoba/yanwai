package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsDbIndexTest {
    @Test
    fun buildsAuthorsDateRangeTypesTagsAndSearchablePosts() {
        val index = MomentsDbIndex.build(
            rows = listOf(
                MomentsDbIndex.Row("sns-1", "wx_alice", 100L, 2, 1, "travel #travel# https://example.com/a.jpg"),
                MomentsDbIndex.Row("sns-2", "wx_alice", 200L, 3, 1, "weekend #travel# https://example.com/b.mp4"),
                MomentsDbIndex.Row("sns-3", "wx_bob", 150L, 5, 0, "blocked post #friends#"),
            ),
            contactNames = mapOf("wx_alice" to "Alice remark"),
        )
        assertEquals(listOf("wx_alice", "wx_bob"), index.authors.map(MomentsAuthor::id))
        assertEquals("Alice remark", index.authors.first().name)
        assertEquals(2, index.authors.first().postCount)
        assertEquals(100L, index.minCreateTimeSeconds)
        assertEquals(200L, index.maxCreateTimeSeconds)
        assertEquals(1, index.typeCounts[MomentsPostType.IMAGE])
        assertEquals(1, index.typeCounts[MomentsPostType.VIDEO])
        assertEquals(1, index.typeCounts[MomentsPostType.LINK])
        assertEquals(2, index.tagCounts["travel"])
        assertEquals(3, index.totalRowCount)
        assertEquals("travel #travel# https://example.com/a.jpg", index.posts.first().text)
        assertEquals("Alice remark", index.toSavedMoments().first().author.name)
        assertEquals(listOf("https://example.com/a.jpg"), index.toSavedMoments().first().mediaUrls)
        assertEquals(setOf("sns-1", "sns-2", "sns-3"),
            index.matchingSnsIds(MomentsFilterCriteria(query = "weekend")))
        assertEquals(setOf("sns-2"), index.matchingSnsIds(MomentsFilterCriteria(types = setOf(MomentsPostType.VIDEO))))
        assertEquals(setOf("sns-3"), index.matchingSnsIds(MomentsFilterCriteria(interceptedOnly = true)))
    }

    @Test
    fun emptyAndTruncatedIndexesKeepExplicitMetadata() {
        val empty = MomentsDbIndex.build(emptyList(), handles = 0)
        assertTrue(empty.posts.isEmpty())
        assertTrue(empty.authors.isEmpty())
        assertNull(empty.minCreateTimeSeconds)
        assertNull(empty.maxCreateTimeSeconds)
        assertFalse(empty.truncated)
        assertEquals(0, empty.totalRowCount)
        val truncated = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns", "wx", 1, 1, 1, "body")),
            truncated = true,
            totalRowCount = 36_141,
        )
        assertTrue(truncated.truncated)
        assertEquals(1, truncated.posts.size)
        assertEquals(36_141, truncated.totalRowCount)
    }

    @Test
    fun pageFailureAfterPartialReadMarksIndexTruncated() {
        val result = MomentsDbIndexPaging.readHandle(
            scannedBefore = 0,
            maxRows = 10,
            pageSize = 2,
            deadlineReached = { false },
            readPage = { offset, limit ->
                if (offset == 2) throw IllegalStateException("page read failed")
                (offset until offset + limit).toList()
            },
        )

        assertEquals(listOf(0, 1), result.rows)
        assertEquals(2, result.scanned)
        assertTrue(result.readable)
        assertTrue(result.truncated)
    }
}

