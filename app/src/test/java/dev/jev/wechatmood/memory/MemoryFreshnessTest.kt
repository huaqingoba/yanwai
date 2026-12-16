package dev.jev.wechatmood.memory

import org.junit.Assert.*
import org.junit.Test

class MemoryFreshnessTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 100L * day

    private fun fact(topic: String, text: String = "记录", time: Long = now - 1) =
        MemoryFact(topic, text, "原话", "对方", 1, time)

    @Test fun shortMediumAndDefaultBoundariesAreExact() {
        assertFalse(MemoryFreshness.isExpired(fact("近期打算", time = now - 30 * day + 1), now))
        assertTrue(MemoryFreshness.isExpired(fact("近期打算", time = now - 30 * day), now))
        assertFalse(MemoryFreshness.isExpired(fact("感情状态", time = now - 60 * day + 1), now))
        assertTrue(MemoryFreshness.isExpired(fact("感情状态", time = now - 60 * day), now))
        assertFalse(MemoryFreshness.isExpired(fact("普通信息", time = now - 90 * day + 1), now))
        assertTrue(MemoryFreshness.isExpired(fact("普通信息", time = now - 90 * day), now))
    }

    @Test fun permanentAndManualFactsDoNotExpire() {
        assertFalse(MemoryFreshness.isExpired(fact("称呼", time = 1), now))
        assertFalse(MemoryFreshness.isExpired(fact("近况", time = 1).copy(manual = true), now))
        assertFalse(MemoryFreshness.isExpired(fact("近期打算", time = 1).copy(validUntil = Long.MAX_VALUE), now))
    }

    @Test fun sourceTimeIsUnchangedWhenUserConfirmsStillValid() {
        val original = fact("近期打算", time = now - 30 * day)
        val book = MemoryBook(mutableMapOf(original.key to original))
        val kept = requireNotNull(book.keepValid(original))
        assertEquals(original.time, kept.time)
        assertEquals(Long.MAX_VALUE, kept.validUntil)
        assertEquals(FactReviewOrigin.USER, kept.lastReview?.origin)
        assertTrue(requireNotNull(kept.lastReview).reviewedAt > 0)
        assertFalse(MemoryFreshness.isExpired(kept, now))
        assertEquals(kept, MemoryBook.read(book.json()).facts[original.key])
    }

    @Test fun newerTidyConclusionUsesTheSourceMessageTime() {
        val old = fact("居住情况", "还在杭州", time = now - 60 * day)
        val newer = old.copy(text = "已经搬到成都", quote = "我搬到成都了", messageId = 2, time = now - day,
            relation = FactRelation.STATE_UPDATE)
        val book = MemoryBook(mutableMapOf(old.key to old))
        book.apply(listOf(MemoryChange(newer)), listOf(newer.messageId))
        assertEquals(newer.time, book.facts[old.key]?.time)
        assertEquals(newer.messageId, book.facts[old.key]?.messageId)
        assertEquals("已经搬到成都", book.facts[old.key]?.text)
    }

    @Test fun oldJsonWithoutFreshnessFieldRemainsReadable() {
        val old = fact("近期打算", time = now - 30 * day).json()
        old.remove("validUntil")
        val restored = MemoryFact.read(old)
        assertEquals(0L, restored.validUntil)
        assertTrue(MemoryFreshness.isExpired(restored, now))
    }

    @Test fun staleExpectedFactCannotConfirmAfterReplacement() {
        val original = fact("近期打算", time = now - 30 * day)
        val latest = original.copy(text = "新的计划", time = now - day, messageId = 2)
        val book = MemoryBook(mutableMapOf(original.key to latest))
        assertNull(book.keepValid(original))
        assertEquals(latest, book.facts[original.key])
    }

    @Test fun replyTurnDropsExpiredAndFutureFactsBeforeFingerprinting() {
        val expired = fact("近期打算", "去体检", now - 30 * day)
        val future = fact("称呼", "叫我小林", now + 1)
        val fresh = fact("称呼", "叫我阿林", now - 1)
        val turn = MemoryTurn(listOf(expired, future, fresh), emptyList())
        val filtered = turn.forReply(now)
        assertEquals(listOf(fresh), filtered.known)
        assertNotEquals(turn.fingerprint(), filtered.fingerprint())
    }
}
