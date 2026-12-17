package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class MomentsAnalysisHistoryTest {
    @Test fun `history is isolated by sns id bounded and supports per entry post and global clearing`() {
        var persisted: String? = null
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true }, maxEntriesPerPost = 3, maxPosts = 10)
        val first = store.save("sns-private-1", "result 1", "文字 + 图1", 100)!!
        store.save("sns-private-1", "result 2", "仅文字", 200)
        store.save("sns-private-1", "result 3", "文字 + 全部图片", 300)
        store.save("sns-private-1", "result 4", "文字 + 图2", 400)
        store.save("sns-private-2", "other post", "仅文字", 250)

        assertEquals(listOf("result 4", "result 3", "result 2"), store.load("sns-private-1").map { it.result })
        assertEquals("文字 + 图2", store.load("sns-private-1").first().scope)
        assertEquals(400L, store.load("sns-private-1").first().createdAt)
        assertEquals(listOf("other post"), store.load("sns-private-2").map { it.result })
        assertFalse(requireNotNull(persisted).contains("sns-private-1"))
        assertFalse(store.deleteEntry("sns-private-1", first.id)) // The oldest record was already evicted.

        val latest = store.load("sns-private-1").first()
        assertTrue(store.deleteEntry("sns-private-1", latest.id))
        assertEquals(2, store.load("sns-private-1").size)
        assertTrue(store.deletePost("sns-private-1"))
        assertTrue(store.load("sns-private-1").isEmpty())
        assertEquals(1, store.postCount())
        assertTrue(store.clearAll())
        assertEquals(0, store.postCount())
        assertTrue(store.load("sns-private-2").isEmpty())
    }

    @Test fun `history rejects blank records and evicts oldest posts when bounded`() {
        var persisted: String? = null
        val store = MomentsAnalysisHistoryStore({ persisted }, { persisted = it; true }, maxEntriesPerPost = 2, maxPosts = 2)
        assertNull(store.save("", "result", "仅文字", 1))
        assertNull(store.save("sns", "", "仅文字", 1))
        store.save("old", "old result", "仅文字", 10)
        store.save("middle", "middle result", "仅文字", 20)
        store.save("new", "new result", "仅文字", 30)
        assertEquals(2, store.postCount())
        assertTrue(store.load("old").isEmpty())
        assertEquals("new result", store.load("new").single().result)
    }
}
