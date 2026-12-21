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

    @Test
    fun fullLibraryKeysetChunkReadsMoreThanFiveThousandRowsAcrossPages() {
        val rows = (0 until 6_000).map { number ->
            MomentsDbIndex.Row("sns-$number", "wx-${number % 80}", 10_000L - number, 1, 1, "body $number")
        }
        val result = readChunk(rows, maxRows = MomentsDbIndexPaging.MAX_ROWS_PER_RUN)

        assertEquals(6_000, result.first.size)
        assertEquals(MomentsDbIndexPaging.Stop.EXHAUSTED, result.second.stop)
        assertFalse(result.second.truncated)
        assertEquals(6_000, result.second.scanned)
    }

    @Test
    fun keysetRowLimitIsTruncatedAndCanContinueAtTheLastKeyWithoutGaps() {
        val rows = (0 until 12).map { number ->
            MomentsDbIndex.Row("sns-${number.toString().padStart(2, '0')}", "wx", 100L - number, 1, 1, "body")
        }
        val first = readChunk(rows, maxRows = 5)
        val second = readChunk(rows, maxRows = 5, after = first.second.after)
        val third = readChunk(rows, maxRows = 5, after = second.second.after)

        assertEquals(5, first.first.size)
        assertEquals(MomentsDbIndexPaging.Stop.ROW_LIMIT, first.second.stop)
        assertTrue(first.second.canContinue)
        assertEquals(5, second.first.size)
        assertEquals(MomentsDbIndexPaging.Stop.ROW_LIMIT, second.second.stop)
        assertEquals(2, third.first.size)
        assertEquals(MomentsDbIndexPaging.Stop.EXHAUSTED, third.second.stop)
        assertFalse(third.second.truncated)
        assertEquals((0 until 12).map { "sns-${it.toString().padStart(2, '0')}" }.toSet(),
            (first.first + second.first + third.first).map { it.snsId }.toSet())
    }

    @Test
    fun keysetTimeoutRetainsPartialPageAndCanResumeWithoutRepeatingRows() {
        val rows = (0 until 9).map { number ->
            MomentsDbIndex.Row("sns-$number", "wx", 100L - number, 1, 1, "body")
        }
        var expired = false
        val first = readChunk(rows, maxRows = 20, pageSize = 3, expireAfterRows = 4) { expired = true }
        val second = readChunk(rows, maxRows = 20, pageSize = 3, after = first.second.after)

        assertEquals(4, first.first.size)
        assertEquals(MomentsDbIndexPaging.Stop.TIMEOUT, first.second.stop)
        assertTrue(first.second.truncated)
        assertEquals(5, second.first.size)
        assertEquals(MomentsDbIndexPaging.Stop.EXHAUSTED, second.second.stop)
        assertFalse(second.second.truncated)
        assertEquals(9, (first.first + second.first).map { it.snsId }.toSet().size)
        assertTrue(expired)
    }

    @Test
    fun builderDeduplicatesKeysetOverlapAndKeepsFullRowCount() {
        val builder = MomentsDbIndex.Builder()
        assertTrue(builder.add("sns-1", "wx", 10, 1, 1, "first"))
        assertFalse(builder.add("sns-1", "wx", 10, 1, 1, "duplicate"))
        assertTrue(builder.add("sns-2", "wx", 9, 1, 1, "second"))

        val index = builder.build(emptyMap(), 1, truncated = false, totalRowCount = 2)
        assertEquals(2, index.posts.size)
        assertEquals(2, index.totalRowCount)
        assertFalse(index.truncated)
    }

    @Test
    fun cancelledKeysetChunkStopsWithoutReadingAndIsMarkedTruncated() {
        val result = MomentsDbIndexPaging.readKeysetChunk<MomentsDbIndex.Row>(
            maxRows = 10,
            pageSize = 2,
            deadlineReached = { false },
            cancelled = { true },
            keyOf = { MomentsDbIndexPaging.Key(it.createTimeSeconds ?: 0, it.snsId.orEmpty()) },
            onRow = { error("Cancelled chunks must not consume rows") },
            readPage = { _, _, _ -> error("Cancelled chunks must not query a page") },
        )

        assertEquals(MomentsDbIndexPaging.Stop.CANCELLED, result.stop)
        assertTrue(result.truncated)
        assertEquals(0, result.scanned)
        assertFalse(result.canContinue)
    }

    @Test
    fun cacheRemainsFreshUntilExplicitInvalidationAndRejectsOldGeneration() {
        val cache = MomentsDbIndexCacheState<String>()
        assertFalse(cache.isFresh())
        val firstGeneration = cache.generation
        assertTrue(cache.publish(firstGeneration, "full"))
        assertTrue(cache.isFresh())
        assertEquals("full", cache.current())

        cache.invalidate()
        assertFalse(cache.isFresh())
        assertFalse(cache.publish(firstGeneration, "stale"))
        val nextGeneration = cache.generation
        assertTrue(cache.publish(nextGeneration, "refreshed"))
        assertEquals("refreshed", cache.current())
        assertTrue(cache.isFresh())
    }

    private fun readChunk(
        allRows: List<MomentsDbIndex.Row>,
        maxRows: Int,
        pageSize: Int = 2_000,
        after: MomentsDbIndexPaging.Key? = null,
        expireAfterRows: Int = Int.MAX_VALUE,
        onTimeout: () -> Unit = {},
    ): Pair<List<MomentsDbIndex.Row>, MomentsDbIndexPaging.Chunk> {
        var timeout = false
        val read = ArrayList<MomentsDbIndex.Row>()
        val result = MomentsDbIndexPaging.readKeysetChunk(
            after = after,
            maxRows = maxRows,
            pageSize = pageSize,
            deadlineReached = { timeout },
            keyOf = { MomentsDbIndexPaging.Key(it.createTimeSeconds ?: 0, it.snsId.orEmpty()) },
            onRow = {
                read += it
                if (read.size >= expireAfterRows) {
                    timeout = true
                    onTimeout()
                }
            },
            readPage = { cursor, limit, consume ->
                val eligible = allRows.filter { row ->
                    cursor == null || row.createTimeSeconds!! < cursor.createTimeSeconds ||
                        row.createTimeSeconds == cursor.createTimeSeconds && row.snsId!! < cursor.snsId
                }
                for (row in eligible.take(limit)) if (!consume(row)) break
            },
        )
        return read to result
    }
}

