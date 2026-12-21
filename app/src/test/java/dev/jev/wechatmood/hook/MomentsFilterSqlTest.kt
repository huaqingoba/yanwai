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
    fun truncatedIndexNeverProducesSnsIdInOrNotInAndKeepsSqlPredicates() {
        val rows = (0 until 802).map { row ->
            MomentsDbIndex.Row(
                "sns-$row", "wx", 1_700_000_000L + row, 2,
                if (row == 0) 1 else 0,
                if (row == 0) "other" else "target #travel#",
            )
        }
        val completeIndex = MomentsDbIndex.build(rows)
        val truncatedIndex = MomentsDbIndex.build(rows, truncated = true)
        val labels = MomentsContactLabelResolver.resolve(
            contactLabelIdsByAuthor = mapOf("wx" to "friends-id"),
            namesById = mapOf("friends-id" to "Friends"),
        )
        val criteria = MomentsFilterCriteria(
            authors = setOf("wx"),
            interceptedOnly = true,
            dateFrom = 1_700_000_000_000L,
            dateTo = 1_700_000_100_000L,
            types = setOf(MomentsPostType.IMAGE),
            tags = setOf("travel"),
            query = "target",
            labels = setOf("Friends"),
        )
        val sql = "SELECT * FROM SnsInfo WHERE (SnsInfo.sourceType & 2) <> 0 ORDER BY createTime DESC LIMIT 10"
        val completeResult = MomentsFilterSql.rewrite(sql, criteria, contactLabels = labels, index = completeIndex)
        val truncatedResult = MomentsFilterSql.rewrite(sql, criteria, contactLabels = labels, index = truncatedIndex)

        assertTrue(completeResult.sql.contains("SnsInfo.snsId NOT IN ("))
        assertTrue(truncatedResult.indexFallback)
        assertFalse(Regex("SnsInfo\\.snsId\\s+(?:NOT\\s+)?IN\\s*\\(", RegexOption.IGNORE_CASE)
            .containsMatchIn(truncatedResult.sql))
        assertFalse(truncatedResult.sql.contains("NOT IN", ignoreCase = true))
        assertTrue(truncatedResult.conditions.contains("labels"))
        assertFalse(truncatedResult.conditions.contains("postIds"))
        assertTrue(truncatedResult.sql.contains("SnsInfo.userName IN ('wx')"))
        assertTrue(truncatedResult.sql.contains("SnsInfo.createTime >= 1700000000"))
        assertTrue(truncatedResult.sql.contains("SnsInfo.createTime <= 1700000100"))
        assertTrue(truncatedResult.sql.contains("(1=1)"))
    }

    @Test
    fun keywordPushesBroadPredicatesToSqlWithoutTruncatedIndexIds() {
        val truncated = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns-index-only", "wx", 10, 1, 1, "unrelated")), truncated = true,
        )
        val baseSql = "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10"
        val withoutIndex = MomentsFilterSql.rewrite(baseSql, MomentsFilterCriteria(query = "春游"))
        val withTruncatedIndex = MomentsFilterSql.rewrite(
            baseSql, MomentsFilterCriteria(query = "春游"), index = truncated,
        )

        listOf(withoutIndex, withTruncatedIndex).forEach { result ->
            assertTrue(result.sql.contains("CAST(SnsInfo.content AS TEXT)"))
            assertTrue(result.sql.contains("lower("))
            assertTrue(result.sql.contains("instr("))
            assertTrue(result.sql.contains("SnsInfo.userName"))
            assertTrue(result.sql.contains("SnsInfo.snsId"))
            assertTrue(result.conditions.contains("query"))
            assertFalse(Regex("SnsInfo\\.snsId\\s+(?:NOT\\s+)?IN\\s*\\(", RegexOption.IGNORE_CASE)
                .containsMatchIn(result.sql))
        }
        assertFalse(withoutIndex.indexFallback)
        assertFalse(withTruncatedIndex.indexFallback)
    }

    @Test
    fun keywordSqlEscapesQuotesAndKeepsAuthorsAndDatesOutsideKeywordOrGroup() {
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE type = 2 ORDER BY createTime DESC LIMIT 10",
            MomentsFilterCriteria(
                authors = setOf("wx_author"),
                dateFrom = 1_700_000_000_000L,
                dateTo = 1_700_000_100_000L,
                query = "O'Brien",
            ),
        )

        assertTrue(result.sql.contains("lower('O''Brien')"))
        assertTrue(result.sql.contains("WHERE (type = 2) AND (SnsInfo.userName IN ('wx_author') AND " +
            "SnsInfo.createTime >= 1700000000 AND SnsInfo.createTime <= 1700000100 AND ("))
        assertTrue(result.sql.contains("OR instr(lower(SnsInfo.userName), lower('O''Brien')) > 0 OR " +
            "instr(CAST(SnsInfo.snsId AS TEXT), 'O''Brien') > 0)"))
        assertTrue(result.conditions.containsAll(listOf("authors", "dateFrom", "dateTo", "query")))
    }

    @Test
    fun keywordUsesLiteralContainsAndEscapesMatchedContactWxids() {
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10",
            MomentsFilterCriteria(query = "50%_off"),
            contactWxids = setOf("wx'o_friend"),
        )

        assertTrue(result.sql.contains("lower('50%_off')"))
        assertTrue(result.sql.contains("SnsInfo.userName IN ('wx''o_friend')"))
    }

    @Test
    fun truncatedIndexUsesAnyTagAndInterceptedContentCoarsePredicates() {
        val truncated = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns-index-only", "wx", 10, 1, 1, "ordinary")), truncated = true,
        )
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10",
            MomentsFilterCriteria(tags = setOf("旅行", "美食"), interceptedOnly = true),
            index = truncated,
        )

        assertTrue(result.sql.contains("instr(lower(CAST(SnsInfo.content AS TEXT)), lower('旅行')) > 0 OR " +
            "instr(lower(CAST(SnsInfo.content AS TEXT)), lower('美食')) > 0"))
        assertTrue(result.sql.contains("SnsInfo.sourceType = 0"))
        assertTrue(result.sql.contains("instr(CAST(SnsInfo.content AS TEXT), '[拦截删除]') > 0"))
        assertTrue(result.conditions.containsAll(listOf("tags", "intercepted")))
        assertFalse(Regex("SnsInfo\\.snsId\\s+(?:NOT\\s+)?IN\\s*\\(", RegexOption.IGNORE_CASE)
            .containsMatchIn(result.sql))
    }

    @Test
    fun completeIndexDoesNotIntersectKeywordWithIndexSearchIds() {
        val complete = MomentsDbIndex.build(
            listOf(MomentsDbIndex.Row("sns-only-index-row", "wx", 10, 1, 1, "index text")),
        )
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo ORDER BY createTime DESC LIMIT 10",
            MomentsFilterCriteria(query = "needle in an older post"),
            index = complete,
        )

        assertTrue(result.sql.contains("instr(lower(CAST(SnsInfo.content AS TEXT)), lower('needle in an older post')) > 0"))
        assertFalse(Regex("SnsInfo\\.snsId\\s+(?:NOT\\s+)?IN\\s*\\(", RegexOption.IGNORE_CASE)
            .containsMatchIn(result.sql))
        assertFalse(result.indexFallback)
    }

    @Test
    fun interceptedGateRemovalPreservesLiteralsCommentsAndOuterParentheses() {
        val index = MomentsDbIndex.build(
            listOf(
                MomentsDbIndex.Row("sns-hidden", "wx", 10, 1, 0, "withdrawn"),
                MomentsDbIndex.Row("sns-visible", "wx", 9, 1, 1, "ordinary"),
            ),
        )
        val sql = "SELECT 'sourceType & 2 <> 0' AS note, other_sourceType & 2 <> 0 AS unrelated, " +
            "/* sourceType & 2 <> 0 */ * FROM SnsInfo " +
            "WHERE ((SnsInfo.sourceType & 2) <> 0) ORDER BY createTime DESC LIMIT 10"
        val result = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(interceptedOnly = true), index = index)

        assertTrue(result.sql.contains("'sourceType & 2 <> 0'"))
        assertTrue(result.sql.contains("other_sourceType & 2 <> 0"))
        assertTrue(result.sql.contains("/* sourceType & 2 <> 0 */"))
        assertTrue(result.sql.contains("WHERE (((1=1))) AND (SnsInfo.snsId IN ('sns-hidden'))"))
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

    @Test
    fun expandsCommaLimitCountWithoutChangingOffset() {
        val numeric = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo LIMIT 25, 10",
            MomentsFilterCriteria(authors = setOf("wx")),
        )
        val bound = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo LIMIT ?, ?",
            MomentsFilterCriteria(authors = setOf("wx")),
            args = arrayOf("25", "10"),
        )

        assertTrue(numeric.sql.contains("LIMIT 25, 1000"))
        assertArrayEquals(arrayOf("25", "1000"), bound.args)
    }

    @Test
    fun expandsLimitBeforeBoundOffsetAndTrailingSemicolon() {
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE userName = ? ORDER BY createTime DESC LIMIT 10 OFFSET ?;",
            MomentsFilterCriteria(authors = setOf("wx_alice")),
            args = arrayOf("wx", "25"),
        )

        assertTrue(result.sql.endsWith("LIMIT 1000 OFFSET ?;"))
        assertArrayEquals(arrayOf("wx", "25"), result.args)
    }

    @Test
    fun ignoresQuestionMarksInCommentsWhenExpandingBoundLimit() {
        val result = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE userName = ? /* ignored ? */ LIMIT ? OFFSET ?",
            MomentsFilterCriteria(authors = setOf("wx_alice")),
            args = arrayOf("wx", "10", "25"),
        )

        assertArrayEquals(arrayOf("wx", "1000", "25"), result.args)
    }

    @Test
    fun cachedModeRelaxesSingleUserSourceAndLocalVisibilityAndKeepsPostGates() {
        val sql = "select *,rowid from SnsInfo  WHERE SnsInfo.userName=\"wxid_x3pui67ehhlw22\" " +
            "AND (sourceType in (8,264,10,266)) AND localFlag in (4098, 5122) " +
            "AND localFlag NOT IN (999) AND type in ( 1,15,54) " +
            "order by SnsInfo.createTime desc ,snsId desc limit 10"
        val result = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = true)

        assertTrue(result.matched)
        assertTrue(result.conditions.contains("cached"))
        assertTrue(result.sql.contains("(1=1)"))
        assertFalse(result.sql.contains("sourceType in (", ignoreCase = true))
        assertFalse(result.sql.contains("localFlag in (", ignoreCase = true))
        assertTrue(result.sql.contains("localFlag NOT IN (999)"))
        assertTrue(result.sql.contains("SnsInfo.userName=\"wxid_x3pui67ehhlw22\""))
        assertTrue(result.sql.contains("type in ( 1,15,54)"))
        assertTrue(result.sql.contains("snsId desc", ignoreCase = true))
        assertTrue(result.sql.contains("limit 1000", ignoreCase = true))
    }

    @Test
    fun cachedModeRewritesBitGateAndBoundLimitWithoutTouchingSnsIdIn() {
        val sql = "SELECT *,rowid FROM SnsInfo WHERE SnsInfo.userName = 'wxid_author' " +
            "AND (SnsInfo.sourceType & 2 != 0) AND SnsInfo.localFlag IN (2, 1026) " +
            "AND SnsInfo.localFlag NOT IN (4) AND snsId IN (1, 2) ORDER BY createTime DESC LIMIT ?"
        val result = MomentsFilterSql.rewrite(
            sql,
            MomentsFilterCriteria(),
            args = arrayOf("10"),
            showCached = true,
        )

        assertTrue(result.matched)
        assertEquals(arrayOf("1000").toList(), result.args.toList())
        assertEquals(2, Regex("\\(1=1\\)").findAll(result.sql).count())
        assertTrue(result.sql.contains("localFlag NOT IN (4)"))
        assertTrue(result.sql.contains("snsId IN (1, 2)"))
        assertFalse(result.sql.contains("sourceType & 2", ignoreCase = true))
        assertFalse(result.sql.contains("localFlag IN (2, 1026)", ignoreCase = true))
    }

    @Test
    fun cachedSingleUserRewritesSnsIdLowerBoundIdempotently() {
        val sql = "SELECT *,rowid FROM SnsInfo WHERE userName = 'wxid_author' " +
            "AND (snsId >= -3465) AND SnsInfo.sourceType IN (8, 264) " +
            "ORDER BY SnsInfo.createTime DESC LIMIT 10"
        val first = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = true)
        val second = MomentsFilterSql.rewrite(first.sql, MomentsFilterCriteria(), showCached = true)

        assertTrue(first.sql.contains("(1=1 or snsId >= -3465)"))
        assertTrue(first.sql.contains("(1=1)"))
        assertTrue(first.sql.contains("LIMIT 1000"))
        assertTrue(first.conditions.contains("snsIdBypass"))
        assertEquals(first.sql, second.sql)
        assertFalse(second.matched)
        assertFalse(second.sql.contains("(1=1 or (1=1 or", ignoreCase = true))
    }

    @Test
    fun cachedSingleUserSupportsQualifiedCaseAndWhitespaceVariantsOfSnsIdBound() {
        val sql = "SELECT * FROM SnsInfo WHERE userName='wxid_author' " +
            "AND SnsInfo . snsId   >=   -3465 AND localFlag IN (2, 1026) LIMIT 10"
        val result = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = true)

        assertTrue(result.sql.contains("(1=1 or SnsInfo . snsId   >=   -3465)"))
        assertTrue(result.sql.contains("(1=1)"))
        assertTrue(result.conditions.contains("snsIdBypass"))
    }

    @Test
    fun cachedSingleUserDoesNotRewriteNonLowerBoundsAndAggregateQuery() {
        val notEqual = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE userName='wxid_author' AND snsId != 0 LIMIT 10",
            MomentsFilterCriteria(), showCached = true,
        )
        val otherComparisons = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE userName='wxid_author' AND snsId <= -3465 " +
                "AND snsId < -2000 AND snsId != 0 LIMIT 10",
            MomentsFilterCriteria(), showCached = true,
        )
        val disabled = MomentsFilterSql.rewrite(
            "SELECT * FROM SnsInfo WHERE userName='wxid_author' AND snsId >= -3465 LIMIT 10",
            MomentsFilterCriteria(), showCached = false,
        )
        val timeline = "SELECT * FROM SnsInfo WHERE snsId >= -3465 ORDER BY createTime DESC LIMIT 10"
        val multiUser = "SELECT * FROM SnsInfo WHERE userName IN ('wxid_one','wxid_two') " +
            "AND snsId >= -3465 ORDER BY createTime DESC LIMIT 10"
        val timelineResult = MomentsFilterSql.rewrite(timeline, MomentsFilterCriteria(), showCached = true)
        val multiUserResult = MomentsFilterSql.rewrite(multiUser, MomentsFilterCriteria(), showCached = true)

        assertTrue(notEqual.sql.contains("snsId != 0"))
        assertFalse(notEqual.conditions.contains("snsIdBypass"))
        assertTrue(otherComparisons.sql.contains("snsId <= -3465"))
        assertTrue(otherComparisons.sql.contains("snsId < -2000"))
        assertTrue(otherComparisons.sql.contains("snsId != 0"))
        assertFalse(otherComparisons.conditions.contains("snsIdBypass"))
        assertEquals("SELECT * FROM SnsInfo WHERE userName='wxid_author' AND snsId >= -3465 LIMIT 10", disabled.sql)
        assertFalse(disabled.matched)
        assertEquals(timeline, timelineResult.sql)
        assertFalse(timelineResult.matched)
        assertEquals(multiUser, multiUserResult.sql)
        assertFalse(multiUserResult.matched)
    }

    @Test
    fun cachedSnsIdReplacementSkipsQuotedAndCommentedText() {
        val sql = "SELECT 'snsId >= -10' AS note, * FROM SnsInfo WHERE userName='wxid_author' " +
            "AND snsId >= -3465 /* snsId >= -1 */ LIMIT 10"
        val result = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = true)

        assertTrue(result.sql.startsWith("SELECT 'snsId >= -10'"))
        assertTrue(result.sql.contains("(1=1 or snsId >= -3465)"))
        assertTrue(result.sql.contains("/* snsId >= -1 */"))
    }

    @Test
    fun cachedModeLeavesAggregateTimelineUnchanged() {
        val sql = "SELECT *,rowid FROM SnsInfo WHERE (sourceType & 2 != 0) AND " +
            "localFlag in (2, 1026) ORDER BY createTime DESC LIMIT 10"
        val result = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = true)

        assertFalse(result.matched)
        assertEquals(sql, result.sql)
        assertTrue(result.conditions.isEmpty())
    }

    @Test
    fun cachedModeCanCombineWithAuthorCriteriaAndAcceptsQuotedSpacingVariants() {
        val sql = "SELECT * FROM SnsInfo WHERE SnsInfo . userName IN ( \"wxid_variant\" ) " +
            "AND ( SOURCEtype IN (8, 264) ) ORDER BY createTime DESC LIMIT 10"
        val result = MomentsFilterSql.rewrite(
            sql,
            MomentsFilterCriteria(authors = setOf("wxid_variant")),
            showCached = true,
        )

        assertTrue(result.matched)
        assertTrue(result.conditions.containsAll(listOf("cached", "authors")))
        assertTrue(result.sql.contains("SnsInfo . userName IN ( \"wxid_variant\" )"))
        assertTrue(result.sql.contains("SnsInfo.userName IN ('wxid_variant')"))
        assertFalse(result.sql.contains("SOURCEtype IN (8, 264)", ignoreCase = true))
        assertTrue(result.sql.contains("LIMIT 1000", ignoreCase = true))
    }

    @Test
    fun cachedModeIsIdempotentAndDisabledModePreservesOriginalSql() {
        val sql = "SELECT * FROM SnsInfo WHERE SnsInfo.userName='wxid_idempotent' AND " +
            "sourceType IN (8, 10) ORDER BY createTime DESC LIMIT 10"
        val first = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = true)
        val second = MomentsFilterSql.rewrite(first.sql, MomentsFilterCriteria(), showCached = true)
        val disabled = MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), showCached = false)

        assertTrue(first.matched)
        assertFalse(second.matched)
        assertEquals(first.sql, second.sql)
        assertFalse(disabled.matched)
        assertEquals(sql, disabled.sql)
    }
}
