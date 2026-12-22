package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsExportMomentCollectionTest {
    @Test
    fun mergeDeduplicatesBySnsIdCombinesLoadedFieldsAndAppliesCurrentCriteria() {
        val indexedDuplicate = SavedMoment(
            snsId = "sns-1",
            author = MomentsAuthor("wx_alice", "Alice remark"),
            createdAt = 100L,
            body = "database row",
            intercepted = false,
            mediaUrls = listOf("https://example.com/index.jpg"),
        )
        val loadedDuplicate = SavedMoment(
            snsId = "sns-1",
            author = MomentsAuthor("wx_alice", "Alice remark"),
            createdAt = 100L,
            body = "loaded full post",
            intercepted = false,
            mediaUrls = listOf("https://example.com/loaded.jpg"),
        )
        val indexedOnly = SavedMoment("sns-2", MomentsAuthor("wx_alice", "Alice remark"), 200L, "database only", false)
        val wrongAuthor = SavedMoment("sns-3", MomentsAuthor("wx_bob", "Bob"), 300L, "loaded full post", false)

        val result = MomentsExportMomentCollection.mergeAndFilter(
            indexed = listOf(indexedDuplicate, indexedOnly, wrongAuthor),
            loaded = listOf(loadedDuplicate),
            criteria = MomentsFilterCriteria(authors = setOf("wx_alice"), query = "loaded"),
        )

        assertEquals(1, result.size)
        assertEquals("sns-1", result.single().snsId)
        assertEquals("loaded full post", result.single().body)
        assertEquals(listOf("https://example.com/loaded.jpg", "https://example.com/index.jpg"), result.single().mediaUrls)
    }

    @Test
    fun blankSnsIdsUseStableFallbackIdentityWhenMerging() {
        val indexed = SavedMoment("", MomentsAuthor("wx_alice", "Alice"), 100L, "same", false)
        val loaded = indexed.copy(mediaUrls = listOf("https://example.com/a.jpg"))

        val result = MomentsExportMomentCollection.mergeAndFilter(
            indexed = listOf(indexed), loaded = listOf(loaded), criteria = MomentsFilterCriteria(),
        )

        assertEquals(1, result.size)
        assertEquals(listOf("https://example.com/a.jpg"), result.single().mediaUrls)
    }

    @Test fun canonicalDuplicateKeepsContactNameLongerBodyAndAllMediaAndComments() {
        val indexed = SavedMoment("-3384687620587965896", MomentsAuthor("wxid_a", "三线品质 刘奕"), 100L,
            "数据库正文", false, sourceType = 1, type = 2,
            mediaUrls = listOf("index.jpg", "shared.jpg"), comments = listOf("共同评论", "索引评论"))
        val loaded = indexed.copy(snsId = "sns_table_-3384687620587965896", author = MomentsAuthor("wxid_a"),
            createdAt = 0L, body = "这是时间线提供的更长的完整正文", intercepted = true, sourceType = null, type = null,
            mediaUrls = listOf("loaded.jpg", "shared.jpg"), comments = listOf("已加载评论", "共同评论"))
        val result = MomentsExportMomentCollection.mergeAndFilter(listOf(indexed), listOf(loaded),
            MomentsFilterCriteria(interceptedOnly = true)).single()

        assertEquals(indexed.snsId, result.snsId)
        assertEquals(indexed.author, result.author)
        assertEquals(loaded.body, result.body)
        assertEquals(100L, result.createdAt)
        assertEquals(1, result.sourceType)
        assertEquals(2, result.type)
        assertTrue(result.intercepted)
        assertEquals(listOf("loaded.jpg", "shared.jpg", "index.jpg"), result.mediaUrls)
        assertEquals(listOf("已加载评论", "共同评论", "索引评论"), result.comments)
    }

    @Test fun validLoadedNameIsPreservedAndMissingIndexFieldsFallBack() {
        val indexed = SavedMoment("42", MomentsAuthor("", ""), 0L, "长一些的数据库正文", false)
        val loaded = SavedMoment("sns_table_42", MomentsAuthor("wxid_a", "时间线昵称"), 200L, "短", false,
            sourceType = 0, type = 3)
        val merged = MomentsExportMomentCollection.mergeAndFilter(listOf(indexed), listOf(loaded), MomentsFilterCriteria()).single()
        assertEquals(loaded.author, merged.author)
        assertEquals(loaded.createdAt, merged.createdAt)
        assertEquals(indexed.body, merged.body)
        assertEquals(0, merged.sourceType)
        assertEquals(3, merged.type)
        assertTrue(merged.intercepted)
    }

    @Test fun differentSnsIdsNeverMergeEvenWhenEverythingElseMatchesAndResultsAreNewestFirst() {
        val first = SavedMoment("1", MomentsAuthor("wxid_a", "Alice"), 100L, "相同正文", false)
        val second = first.copy(snsId = "2", createdAt = 200L)
        val result = MomentsExportMomentCollection.mergeAndFilter(listOf(first, second),
            listOf(first.copy(snsId = "sns_table_1")), MomentsFilterCriteria())
        assertEquals(listOf("2", "1"), result.map { MomentsSnsId.canonical(it.snsId) })
    }

    @Test fun fullLibraryAndTenLoadedDuplicatesDoNotGrowTheCandidateCount() {
        val indexed = (1..36_154).map { id -> SavedMoment(id.toString(), MomentsAuthor("wxid_a", "联系人别名"),
            id.toLong(), "正文 $id", false) }
        val loaded = indexed.take(10).map { it.copy(snsId = "sns_table_${it.snsId}", author = MomentsAuthor("wxid_a")) }
        val merged = MomentsExportMomentCollection.mergeAndFilter(indexed, loaded, MomentsFilterCriteria())
        assertEquals(36_154, merged.size)
        assertEquals(36_154, merged.map(MomentsExportNaming::exportIdentity).toSet().size)
        assertTrue(merged.all { it.author.name == "联系人别名" })
    }
}
