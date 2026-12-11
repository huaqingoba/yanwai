package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class MoodStoreTest {
    @Test fun overflowEvictsLeastRecentlyUsedAndKeepsVisibleAndInFlightResults() {
        MoodStore.clear()
        try {
            val mood = Mood("平静", 0.0, 0, "")
            fun complete(key: String) = assertTrue(MoodStore.complete(requireNotNull(MoodStore.acquire(key)), mood))
            complete("visible")
            MoodStore.pinVisible(setOf("visible"))
            val pending = requireNotNull(MoodStore.acquire("in-flight"))
            repeat(MoodStore.CAPACITY - 2) { complete("old-$it") }
            assertNotNull(MoodStore.get("old-0")) // Refresh this entry's LRU position.
            complete("next")
            assertNull(MoodStore.get("old-1"))
            assertNotNull(MoodStore.get("old-0"))
            repeat(500) { complete("overflow-$it") }
            assertEquals(MoodStore.CAPACITY, MoodStore.workingSize())
            assertSame(mood, MoodStore.get("visible"))
            assertTrue(MoodStore.complete(pending, mood))
            assertSame(mood, MoodStore.get("in-flight"))
            assertEquals(MoodStore.CAPACITY, MoodStore.size())
        } finally { MoodStore.clear() }
    }

    @Test fun allPinnedEntriesRejectNewWorkUntilConversationUnpins() {
        MoodStore.clear()
        try {
            val mood = Mood("平静", 0.0, 0, "")
            val keys = (0 until MoodStore.CAPACITY).map { "current-$it" }.toSet()
            MoodStore.pinVisible(keys)
            keys.forEach { assertTrue(MoodStore.complete(requireNotNull(MoodStore.acquire(it)), mood)) }
            assertNull(MoodStore.acquire("new"))
            assertEquals(MoodStore.CAPACITY, MoodStore.workingSize())
            assertTrue(keys.all { MoodStore.get(it) === mood })
            MoodStore.pinVisible(emptySet())
            assertNotNull(MoodStore.acquire("new"))
            assertEquals(MoodStore.CAPACITY, MoodStore.workingSize())
        } finally { MoodStore.clear() }
    }

    @Test fun evictedFailureDeadlinesAreRemovedAndRestoredResultsStayBounded() {
        MoodStore.clear()
        try {
            val failure = CachedAnalysisResult.failure()
            repeat(500) { index ->
                val claim = requireNotNull(MoodStore.acquire("failure-$index"))
                MoodStore.complete(claim, failure)
            }
            assertEquals(MoodStore.CAPACITY, MoodStore.failureSize())
            assertEquals(MoodStore.CAPACITY, MoodStore.size())
            MoodStore.failureDeadline("unknown", CachedAnalysisResult(failure, "{}", System.currentTimeMillis()))
            assertEquals(MoodStore.CAPACITY, MoodStore.failureSize())
            MoodStore.clear()
            val cached = CachedAnalysisResult(Mood("平静", 0.0, 0, ""), "{}", System.currentTimeMillis())
            repeat(500) { assertTrue(MoodStore.restore("restored-$it", cached)) }
            assertEquals(MoodStore.CAPACITY, MoodStore.size())
        } finally { MoodStore.clear() }
    }

    @Test fun `stale owner cannot complete or release a new request for the same key`() {
        MoodStore.clear()
        val old = requireNotNull(MoodStore.acquire("owned"))
        assertTrue(MoodStore.release(old))
        val current = requireNotNull(MoodStore.acquire("owned"))
        val mood = Mood("平静", 0.0, 0, "")
        assertFalse(MoodStore.complete(old, mood))
        assertFalse(MoodStore.release(old))
        assertNull(MoodStore.acquire("owned"))
        assertTrue(MoodStore.complete(current, mood))
        assertEquals(mood, MoodStore.get("owned"))
        assertNull(MoodStore.acquire("owned"))
        MoodStore.clear()
    }

    @Test fun `clearing invalidates in flight owners rather than allowing old results to repopulate cache`() {
        MoodStore.clear()
        val old = requireNotNull(MoodStore.acquire("clear"))
        MoodStore.clear()
        assertFalse(MoodStore.complete(old, Mood("平静", 0.0, 0, "")))
        assertNull(MoodStore.get("clear"))
    }
    @Test fun `same wording in different contexts or message positions cannot reuse result`() {
        val first = AnalysisInput("好的", "friend", listOf(ContextMessage("我", "明天可以吗")), 1)
        assertNotEquals(first.key, first.copy(context = listOf(ContextMessage("我", "现在就做"))).key)
        assertNotEquals(first.key, first.copy(messageId = 2).key)
        assertNotEquals(first.key, first.copy(context = listOf(ContextMessage("对方", "明天可以吗"))).key)
        assertEquals(first.key, first.copy().key)
    }
    @Test fun `different messages with Java hash collision must not share a card result`() {
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertNotEquals(MoodStore.keyOf("Aa", "friend"), MoodStore.keyOf("BB", "friend"))
    }
    @Test fun `same message in different conversations stays separate`() {
        assertNotEquals(MoodStore.keyOf("你好", "one"), MoodStore.keyOf("你好", "two"))
        assertEquals(MoodStore.keyOf("你好", "one"), MoodStore.keyOf("你好", "one"))
    }
}
