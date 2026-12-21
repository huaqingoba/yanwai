package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Test

class MomentsExportMomentCollectionTest {
    @Test
    fun mergeDeduplicatesBySnsIdPrefersLoadedRowsAndAppliesCurrentCriteria() {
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
        assertEquals(listOf("https://example.com/loaded.jpg"), result.single().mediaUrls)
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
}
