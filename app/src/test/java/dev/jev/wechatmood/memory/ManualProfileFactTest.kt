package dev.jev.wechatmood.memory

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ManualProfileFactTest {
    @Test fun sameTopicEntriesHaveIndependentKeysAndKeepPriorityAndValiditySeparate() {
        val book = MemoryBook()
        val first = ManualProfileFact.add(book, UUID.randomUUID().toString(), "饮食偏好", "对花生过敏", true, true, 10_000)
        val second = ManualProfileFact.add(book, UUID.randomUUID().toString(), "饮食偏好", "不太吃辣", false, false, 20_000)

        assertNotEquals(first.key, second.key)
        assertEquals(2, book.facts.size)
        assertTrue(first.important)
        assertTrue(first.isLongTerm)
        assertFalse(second.important)
        assertFalse(second.isLongTerm)
        assertEquals(FactFreshness.CONFIRMED, MemoryFreshness.info(first, 999_999_999).state)
        assertEquals(FactFreshness.FRESH, MemoryFreshness.info(second, 20_001).state)
        assertEquals(listOf(first, second), MemoryBook.read(book.json()).facts.values.toList())
    }

    @Test fun retryIsIdempotentAndManualFactsRemainSeparateFromContactBackground() {
        val book = MemoryBook()
        val id = UUID.randomUUID().toString()
        val saved = ManualProfileFact.add(book, id, "边界", "不接语音电话", true, true, 10_000)
        assertEquals(saved, ManualProfileFact.add(book, id, "边界", "不接语音电话", true, true, 10_000))
        assertEquals(1, book.facts.size)
        assertTrue(book.facts.values.single().quote.isEmpty())
        assertEquals(0, book.facts.values.single().messageId)
    }

    @Test fun deletingAndEditingManualEntriesKeepsIndependentIdAndUpdatesFlags() {
        val book = MemoryBook()
        val first = ManualProfileFact.add(book, UUID.randomUUID().toString(), "计划", "去上海", false, false, 10_000)
        val edited = FactEdit(first, "准备去上海", important = true, longTerm = true)
        assertTrue(book.correct(listOf(edited)))
        val updated = requireNotNull(book.facts[first.key])
        assertEquals(first.entryId, updated.entryId)
        assertTrue(updated.important)
        assertTrue(updated.isLongTerm)
        assertTrue(book.correct(listOf(FactEdit(updated, null))))
        assertTrue(book.facts.isEmpty())
        assertTrue(first.key in book.retired)
    }

    @Test fun rejectsInvalidManualFieldsAndMalformedEntryIds() {
        val book = MemoryBook()
        assertThrows(IllegalArgumentException::class.java) {
            ManualProfileFact.add(book, "not-uuid", "主题", "内容", false, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManualProfileFact.add(book, UUID.randomUUID().toString(), "\n", "内容", false, false)
        }
        assertTrue(book.facts.isEmpty())
    }
}
