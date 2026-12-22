package dev.jev.wechatmood.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsCachedSqlRestoreTest {
    private val nativeSourceTypes = "8,264,10,266,12,268,14,270,24,280,26,282,28,284,30,286," +
        "72,328,74,330,76,332,78,334,88,344,90,346,92,348,94,350," +
        "136,392,138,394,140,396,142,398,152,408,154,410,156,412,158,414," +
        "200,456,202,458,204,460,206,462,216,472,218,474,220,476,222,478"
    private val singleUserSelect = "select *,rowid from SnsInfo WHERE SnsInfo.userName='wxid_author'"
    private val deviceSql = "select *,rowid from SnsInfo  WHERE SnsInfo.userName=\"wxid_z1jz4kpbultx22\" " +
        "AND (1=1) AND type in ( 1,2 , ... ,60) AND  (1=1 or snsId >= -3493406184559005081 )  " +
        "order by SnsInfo.head desc ,snsId desc"

    @Test
    fun restoresDeviceSqlWhenCachedModeIsDisabledAndCriteriaAreEmpty() {
        val result = restore(deviceSql)

        assertTrue(result.matched)
        assertTrue(result.sql.startsWith("select *,rowid from SnsInfo  WHERE " +
            "SnsInfo.userName=\"wxid_z1jz4kpbultx22\" AND (sourceType & 2 != 0 )"))
        assertTrue(result.sql.contains("(sourceType & 2 != 0 )"))
        assertTrue(Regex("\\(snsId\\s*>=\\s*-3493406184559005081\\s*\\)").containsMatchIn(result.sql))
        assertFalse(result.sql.contains("(1=1 or snsId"))
        assertEquals(listOf("restoreCached"), result.conditions)
        assertNull(result.cachedUserName)
        assertFalse(result.indexFallback)
    }

    @Test
    fun restoreOnlyPreservesNumericLimitOffsetAndSemicolon() {
        listOf("limit 10", "LIMIT 10 OFFSET 25;", "LIMIT 25, 10", "LIMIT 2000").forEach { suffix ->
            val result = restore("$singleUserSelect AND (1=1) $suffix")

            assertTrue(result.matched)
            assertTrue(result.sql, result.sql.endsWith(suffix))
            assertEquals(listOf("restoreCached"), result.conditions)
        }
    }

    @Test
    fun restoreOnlyPreservesBoundLimitsAndArguments() {
        val originalArgs = arrayOf("-123", "10", "25")
        val result = restore(
            "$singleUserSelect AND (1=1) AND (1=1 or snsId >= ?) LIMIT ? OFFSET ?",
            originalArgs,
        )

        assertTrue(result.sql.contains("(snsId >= ?)"))
        assertTrue(result.sql.endsWith("LIMIT ? OFFSET ?"))
        assertSame(originalArgs, result.args)
        assertArrayEquals(arrayOf("-123", "10", "25"), originalArgs)
        val commaArgs = arrayOf("25", "10")
        assertSame(commaArgs, restore("$singleUserSelect AND (1=1) LIMIT ?, ?", commaArgs).args)
    }

    @Test
    fun restoresSignedAndBoundQualifiedSnsIdVariants() {
        val bounds = listOf(
            "snsId >= -123", "snsId >= +123", "snsId >= 0", "snsId >= ?",
            "SnsInfo.snsId >= -3493406184559005081", "sNsInFo . SnSiD   >=   ?",
        )
        bounds.forEach { bound ->
            val result = restore("$singleUserSelect AND ( 1 = 1 Or $bound ) LIMIT 10")

            assertTrue(result.sql, result.sql.contains("(${bound.trimEnd()})"))
            assertFalse(result.sql.contains("Or $bound"))
            assertTrue(result.matched)
            assertNull(result.cachedUserName)
        }
    }

    @Test
    fun restoresOnlyTheKnownExpandedSourceTypeSet() {
        val result = restore("$singleUserSelect AND (sourceType in (0,2,$nativeSourceTypes)) LIMIT 10")

        assertEquals("$singleUserSelect AND (sourceType in ($nativeSourceTypes)) LIMIT 10", result.sql)
        assertTrue(result.matched)
        assertEquals(listOf("restoreCached"), result.conditions)
    }

    @Test
    fun restoresSignedQualifiedAndBoundSnsIdBypasses() {
        val variations = listOf(
            "(1=1 or snsId >= -123)" to "snsId >= -123",
            "( 1 = 1 OR snsId >= +123 )" to "snsId >= +123",
            "(1=1 or snsId >= ?)" to "snsId >= ?",
            "(1 = 1 or SnsInfo.snsId >= -3493406184559005081)" to
                "SnsInfo.snsId >= -3493406184559005081",
            "( 1 = 1 OR SnsInfo . snsId   >=   ? )" to "SnsInfo . snsId   >=   ?",
        )
        variations.forEach { (bypass, lowerBound) ->
            val result = restore("$singleUserSelect AND $bypass LIMIT 10")

            assertTrue(result.sql, result.sql.contains("(${lowerBound.trimEnd()})"))
            assertFalse(result.sql.contains("1 = 1", ignoreCase = true))
            assertTrue(result.matched)
        }
    }

    @Test
    fun leavesOtherSnsIdComparisonsAndOtherOrPredicatesUnchanged() {
        listOf(
            "snsId <= -123", "snsId < -123", "snsId != -123", "snsId > -123",
            "other_snsId >= -123", "Other.snsId >= -123", "createTime >= -123",
            "snsId >= -123 AND type=1", "localFlag >= -123",
        ).forEach { comparison -> assertUnchanged("$singleUserSelect AND (1=1 or $comparison) LIMIT 10") }
    }

    @Test
    fun restoresSourceTypeListOnlyWhenTheCompleteExpandedSetMatches() {
        val changed = listOf(
            "(sourceType in (0,2,$nativeSourceTypes))",
            "(SnsInfo.sourceType IN (2, $nativeSourceTypes, 0, 2))",
            "(SnsInfo . SoUrCeTyPe  iN (0, 2, ${nativeSourceTypes.replace(",", ", ")}))",
        )
        changed.forEach { gate ->
            val result = restore("$singleUserSelect AND $gate LIMIT 10")

            assertTrue(result.matched)
            assertFalse(result.sql.contains("sourceType in (0", ignoreCase = true))
            assertTrue(result.sql.contains(nativeSourceTypes))
        }
        listOf(
            "(sourceType in ($nativeSourceTypes))",
            "(sourceType in (0,2,8,264))",
            "(sourceType in (0,2,$nativeSourceTypes,999))",
            "(sourceType in (0,2,$nativeSourceTypes,999999999999999999999))",
            "(other_sourceType in (0,2,$nativeSourceTypes))",
            "(localFlag in (0,2,$nativeSourceTypes))",
        ).forEach { gate -> assertUnchanged("$singleUserSelect AND $gate LIMIT 10") }
    }

    @Test
    fun restoresOnlyCodeAndOnlyWithinASingleUserSnsInfoSelect() {
        val protected = "'(1=1) (1=1 or snsId >= -1) (sourceType in (0,2,$nativeSourceTypes))'"
        val sql = "SELECT $protected AS note, \"(1=1)\", `(1=1)`, [(1=1)] FROM SnsInfo " +
            "WHERE userName='wxid_author' AND (1=1) AND note != 'escaped''(1=1)' " +
            "/* (1=1) */ AND (1=1 or snsId >= -4) -- (1=1)\nLIMIT 10"
        val result = restore(sql)

        assertTrue(result.sql, result.sql.startsWith("SELECT $protected AS note"))
        assertTrue(result.sql.contains("AND (sourceType & 2 != 0 )"))
        assertTrue(result.sql.contains("AND (snsId >= -4)"))
        assertTrue(result.sql.contains("/* (1=1) */"))
        assertTrue(result.sql.contains("-- (1=1)"))
        listOf(
            "select *,rowid from SnsInfo  where  (1=1)  AND  (1=1 or snsId >= -123 )",
            "SELECT * FROM SnsInfo WHERE userName IN ('wxid_one','wxid_two') AND (1=1)",
            "SELECT * FROM SnsInfo WHERE userName='wxid_one' OR userName='wxid_two' AND (1=1)",
            "SELECT * FROM SnsInfo WHERE userName != 'wxid_author' AND (1=1)",
            "SELECT * FROM rcontact WHERE userName='wxid_author' AND (1=1)",
            "UPDATE SnsInfo SET sourceType=0 WHERE userName='wxid_author' AND (1=1)",
            "DELETE FROM SnsInfo WHERE userName='wxid_author' AND (1=1)",
        ).forEach(::assertUnchanged)
    }

    @Test
    fun restoringAllFormsIsIdempotentAndLeavesNativeSqlAlone() {
        val sql = "$singleUserSelect AND (1=1) AND (sourceType in (0,2,$nativeSourceTypes)) " +
            "AND (1=1 or SnsInfo.snsId >= -123) LIMIT 10"
        val first = restore(sql)
        val second = restore(first.sql)

        assertTrue(first.matched)
        assertFalse(second.matched)
        assertEquals(first.sql, second.sql)
        assertEquals(listOf("restoreCached"), first.conditions)
        assertTrue(second.conditions.isEmpty())
        assertUnchanged("$singleUserSelect AND (sourceType & 2 != 0 ) " +
            "AND (sourceType in ($nativeSourceTypes)) AND (snsId >= -123) LIMIT 10")
    }

    @Test
    fun restoreOnlyPreservesNumericBoundLimitAndOffset() {
        listOf("LIMIT 10", "LIMIT 10 OFFSET 25", "LIMIT 25, 10", "LIMIT 2000").forEach { suffix ->
            val sql = "$singleUserSelect AND (1=1) $suffix"
            val result = restore(sql)

            assertTrue(result.matched)
            assertTrue(result.sql, result.sql.endsWith(suffix))
        }
        val originalArgs = arrayOf("10", "25")
        val bound = restore("$singleUserSelect AND (1=1) LIMIT ? OFFSET ?", originalArgs)
        assertTrue(bound.matched)
        assertTrue(bound.sql.endsWith("LIMIT ? OFFSET ?"))
        assertArrayEquals(arrayOf("10", "25"), bound.args)
        val commaArgs = arrayOf("25", "10")
        val comma = restore("$singleUserSelect AND (1=1) LIMIT ?, ?", commaArgs)
        assertTrue(comma.matched)
        assertTrue(comma.sql.endsWith("LIMIT ?, ?"))
        assertArrayEquals(arrayOf("25", "10"), comma.args)
    }

    @Test
    fun activeCriteriaRestoreBeforeAppendingFiltersAndExpandLimit() {
        val result = MomentsFilterSql.rewrite(
            "$singleUserSelect AND (1=1) AND (1=1 or snsId >= -123) LIMIT 10",
            MomentsFilterCriteria(query = "+1岁"),
        )

        assertTrue(result.matched)
        assertTrue(result.sql.contains("(sourceType & 2 != 0 )"))
        assertTrue(result.sql.contains("(snsId >= -123)"))
        assertTrue(result.sql.contains("lower('+1岁')"))
        assertTrue(result.sql.endsWith("LIMIT 1000"))
        assertEquals(listOf("restoreCached", "query"), result.conditions)
        assertNull(result.cachedUserName)
    }

    @Test
    fun activePostFiltersRestoreBeforeAppendingPredicatesAndRetainFallbacks() {
        val sql = "$singleUserSelect AND (1=1) LIMIT 10"
        val criteria = MomentsFilterCriteria(tags = setOf("travel"))
        val result = MomentsFilterSql.rewrite(sql, criteria, allowIndexScan = false)

        assertTrue(result.indexFallback)
        assertTrue(result.sql.contains("(sourceType & 2 != 0 )"))
        assertTrue(result.sql.contains("lower('travel')"))
        assertTrue(result.sql.endsWith("LIMIT 1000"))
        assertTrue(result.conditions.containsAll(listOf("restoreCached", "tags")))
    }

    @Test
    fun preparedRewriteCacheSeparatesBothCachedToggleStates() {
        val sql = "$singleUserSelect AND (1=1) AND (1=1 or snsId >= -123) LIMIT 10"
        val criteria = MomentsFilterCriteria(tags = setOf("travel"))
        val index = MomentsDbIndex.build(listOf(
            MomentsDbIndex.Row("1", "wxid_author", 2L, 1, 10, "#travel#"),
            MomentsDbIndex.Row("2", "wxid_author", 1L, 1, 10, "other"),
        ))
        val enabledRequest = MomentsDbIndexSqlRequest(sql, criteria, showCached = true)
        val disabledRequest = MomentsDbIndexSqlRequest(sql, criteria, showCached = false)
        val enabled = MomentsFilterSql.prepare(enabledRequest, index)
        val disabled = MomentsFilterSql.prepare(disabledRequest, index)

        assertFalse(enabledRequest == disabledRequest)
        assertEquals("wxid_author", enabled.cachedUserName)
        assertNull(disabled.cachedUserName)
        assertTrue(enabled.sql.contains("1=1 or snsId >= -123"))
        assertTrue(disabled.sql.contains("sourceType & 2 != 0"))
        assertTrue(disabled.sql.contains("snsId >= -123"))
        assertTrue(disabled.conditions.containsAll(listOf("restoreCached", "postIds", "tags")))
        assertSame(enabled, MomentsFilterSql.rewrite(
            sql, criteria, index = index, showCached = true, allowIndexScan = false,
        ))
        assertSame(disabled, MomentsFilterSql.rewrite(
            sql, criteria, index = index, showCached = false, allowIndexScan = false,
        ))
    }

    @Test
    fun nestedSelectsAndQuotedOrCommentedUsernameDoNotCountAsSingleUserScopes() {
        listOf(
            "SELECT * FROM SnsInfo WHERE snsId IN (SELECT snsId FROM SnsInfo " +
                "WHERE userName='wxid_author') AND (1=1)",
            "SELECT * FROM SnsInfo WHERE note='userName=''wxid_author''' AND (1=1)",
            "SELECT * FROM SnsInfo WHERE (1=1) /* userName='wxid_author' */",
            "SELECT * FROM SnsInfo WHERE (userName='wxid_author' OR type=1) AND (1=1)",
        ).forEach(::assertUnchanged)
    }

    private fun restore(sql: String, args: Array<String> = emptyArray()): MomentsFilterSql.RewriteResult =
        MomentsFilterSql.rewrite(sql, MomentsFilterCriteria(), args = args, showCached = false)

    private fun assertUnchanged(sql: String) {
        val result = restore(sql)
        assertEquals(sql, result.sql)
        assertFalse(result.matched)
        assertTrue(result.conditions.isEmpty())
        assertNull(result.cachedUserName)
    }
}
