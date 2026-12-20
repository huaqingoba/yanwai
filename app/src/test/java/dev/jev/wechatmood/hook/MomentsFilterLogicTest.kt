package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsFilterLogicTest {
    private val alice = MomentsAuthor("wx_alice", "Alice")
    private val bob = MomentsAuthor("wx_bob", "Bob")

    @Test fun emptySelectionMeansAllAuthors() {
        assertTrue(MomentsFilterLogic.matchesAuthor(alice.id, emptySet()))
        assertTrue(MomentsFilterLogic.matchesAuthor(bob.id, emptySet()))
        assertEquals(setOf("wx_alice", "wx_bob"), MomentsFilterLogic.selectedOrAll(listOf(alice, bob), true))
    }

    @Test fun selectedAuthorsAreAnIntersectionFilter() {
        assertTrue(MomentsFilterLogic.matchesAuthor(alice.id, setOf(alice.id)))
        assertFalse(MomentsFilterLogic.matchesAuthor(bob.id, setOf(alice.id)))
        assertEquals(emptySet<String>(), MomentsFilterLogic.selectedOrAll(listOf(alice, bob), false))
    }

    @Test fun authorSearchMatchesNameAndWxidCaseInsensitively() {
        assertTrue(MomentsFilterLogic.matchesSearch(alice, "ali"))
        assertTrue(MomentsFilterLogic.matchesSearch(alice, "WX_ALI"))
        assertFalse(MomentsFilterLogic.matchesSearch(alice, "bob"))
        assertEquals(listOf(alice), MomentsFilterLogic.filterAuthors(listOf(bob, alice), "alice"))
    }

    @Test fun savedMomentSearchMatchesAuthorBodyAndSnsId() {
        val moment = SavedMoment("sns-42", alice, 100L, "今天下雨了", intercepted = true)
        assertTrue(MomentsFilterLogic.matchesSearch(moment, "下雨"))
        assertTrue(MomentsFilterLogic.matchesSearch(moment, "sns-42"))
        assertTrue(MomentsFilterLogic.matchesSearch(moment, "alice"))
        assertFalse(MomentsFilterLogic.matchesSearch(moment, "午餐"))
    }

    @Test fun savedMomentFilterCombinesAuthorAndSearch() {
        val records = listOf(
            SavedMoment("one", alice, 100L, "早餐", false),
            SavedMoment("two", bob, 200L, "晚餐", false),
            SavedMoment("three", alice, 300L, "晚餐", true),
        )
        assertEquals(listOf("three"), MomentsFilterLogic.filterMoments(records, setOf(alice.id), "晚餐").map { it.snsId })
        assertEquals(listOf("three", "two"), MomentsFilterLogic.filterMoments(records, emptySet(), "晚餐").map { it.snsId })
    }

    @Test fun protobufTextDecoderKeepsInterceptMarkerWithoutThrowing() {
        val decoded = MomentsContentDecoder.decode("\u0000[拦截删除] 这是保留下来的文字\u0000")
        assertTrue(decoded.startsWith("[拦截删除]"))
        assertTrue(MomentsContentDecoder.isIntercepted("[拦截删除] text"))
        assertEquals("（正文暂无法从 SnsObject protobuf 提取）", MomentsContentDecoder.decode(byteArrayOf(0, 1, 2)))
    }
}
