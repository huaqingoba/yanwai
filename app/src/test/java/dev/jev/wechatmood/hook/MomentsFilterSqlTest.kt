package dev.jev.wechatmood.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsFilterSqlTest {
    @Test
    fun appendsToSelectStarRowidQueryAndExpandsLimit() {
        val result = MomentsFilterSql.rewrite(
            "select *,rowid from SnsInfo where SnsInfo.userName != '' ORDER BY createTime DESC LIMIT 10 OFFSET 0",
            MomentsFilterCriteria(authors = setOf("wx_alice")),
        )
        assertTrue(result.matched)
        assertTrue(result.sql.contains("WHERE (SnsInfo.userName != '') AND (SnsInfo.userName IN ('wx_alice'))"))
        assertTrue(result.sql.endsWith("LIMIT 1000 OFFSET 0"))
        assertEquals(listOf("authors"), result.conditions)
    }

    @Test
    fun wrapsExistingOrAndAddsDateAndAuthorPredicates() {
        val result = MomentsFilterSql.rewrite(
            "SELECT rowid, * FROM SnsInfo WHERE (sourceType & 2) <> 0 OR type = 5 ORDER BY createTime DESC LIMIT 10 OFFSET 0",
            MomentsFilterCriteria(authors = setOf("wx_alice"), dateFrom = 1_700_000_000_000L, dateTo = 1_700_086_400_000L),
        )
        assertTrue(result.sql, result.sql.contains("WHERE ((sourceType & 2) <> 0 OR type = 5) AND (SnsInfo.userName IN ('wx_alice') AND SnsInfo.createTime >= 1700000000 AND SnsInfo.createTime <= 1700086400)"))
        assertTrue(result.sql.contains("LIMIT 1000 OFFSET 0"))
    }

    @Test
    fun insertsWhereBeforeOrderByWhenMissing() {
        val result = MomentsFilterSql.rewrite(
            "SELECT *,rowid FROM SnsInfo ORDER BY createTime DESC LIMIT 10 OFFSET 0",
            MomentsFilterCriteria(dateFrom = 1_700_000_000_999L),
        )
        assertTrue(result.sql.contains("FROM SnsInfo WHERE (SnsInfo.createTime >= 1700000000) ORDER BY"))
        assertTrue(result.sql.endsWith("LIMIT 1000 OFFSET 0"))
    }

    @Test
    fun emptyCriteriaAndNonSnsQueriesAreUnchanged() {
        val sql = "SELECT * FROM SnsInfo LIMIT 10"
        assertFalse(MomentsFilterSql.rewrite(sql, MomentsFilterCriteria()).matched)
        assertEquals(sql, MomentsFilterSql.rewrite(sql, MomentsFilterCriteria()).sql)
        assertFalse(MomentsFilterSql.rewrite("SELECT * FROM rcontact", MomentsFilterCriteria(authors = setOf("wx"))).matched)
    }

    @Test
    fun emptyPostMatchSetBecomesFalsePredicate() {
        val index = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns-1", "wx", 10, 1, 1, "ordinary body")),
        )
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10 OFFSET 0",
            MomentsFilterCriteria(tags = setOf("missing")), index = index,
        )
        assertTrue(result.sql.contains("WHERE (0)"))
    }

    @Test
    fun onlyInterceptedFilterRemovesWeChatNormalPostGate() {
        val index = MomentsDbIndex.build(
            listOf(
                MomentsDbIndex.Row("sns-hidden", "wx", 10, 1, 0, "withdrawn"),
                MomentsDbIndex.Row("sns-visible", "wx", 9, 1, 1, "ordinary"),
            ),
        )
        val sql = "SELECT * FROM SnsInfo WHERE (SnsInfo.sourceType & 2) <> 0 ORDER BY createTime DESC LIMIT 10"
        val normalFilter = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(authors = setOf("wx")))
        val interceptedFilter = MomentsFilterSql.rewrite(
            sql, MomentsFilterCriteria(interceptedOnly = true), index = index,
        )
        assertTrue(normalFilter.sql.contains("(SnsInfo.sourceType & 2) <> 0"))
        assertTrue(interceptedFilter.sql.contains("(1=1)"))
        assertTrue(interceptedFilter.sql.contains("SnsInfo.snsId IN ('sns-hidden')"))
    }

    @Test
    fun truncatedIndexLeavesPostFilterToAdapterFallback() {
        val index = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns-known", "wx", 10, 2, 1, "#travel#")), truncated = true,
        )
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10",
            MomentsFilterCriteria(tags = setOf("travel")), index = index,
        )
        assertTrue(result.indexFallback)
        assertFalse(result.sql.contains("SnsInfo.snsId"))
    }

    @Test
    fun allMatchingIndexStillExpandsInitialLimit() {
        val index = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns-match", "wx", 10, 1, 1, "#travel#")),
        )
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10 OFFSET 0",
            MomentsFilterCriteria(tags = setOf("travel")), index = index,
        )
        assertTrue(result.matched)
        assertTrue(result.sql.endsWith("LIMIT 1000 OFFSET 0"))
    }

    @Test
    fun expandsBoundLimitArgumentWithoutChangingOtherArguments() {
        val originalArgs = arrayOf("wx", "10")
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE userName = ? ORDER BY createTime DESC LIMIT ? OFFSET 0",
            MomentsFilterCriteria(authors = setOf("wx_alice")), args = originalArgs,
        )
        assertArrayEquals(arrayOf("wx", "1000"), result.args)
        assertArrayEquals(arrayOf("wx", "10"), originalArgs)
    }
}
