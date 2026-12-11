package dev.jev.wechatmood.memory

import org.junit.Assert.*
import org.junit.Test

/**
 * 2.33 没有专门覆盖这两条行为，但它们是本次移植的验收重点：
 * 1. 自动整理只压缩自动生成的档案，手动（用户纠正）记录必须原样保留；
 * 2. 连续 4 次整理失败后彻底停掉自动重试（防烧钱），只有显式「立即整理」能恢复。
 */
class MemoryRetentionTest {
    private fun autoFact(topic: String, time: Long, id: Long, speaker: String = "对方") =
        MemoryFact(topic, "自动记录$topic", "原话$topic", speaker, id, time)

    private fun manualFact(topic: String, time: Long) =
        MemoryFact(topic, "手动记录$topic", "原话$topic", "对方", 900_000 + time, time, manual = true)

    private fun sample(id: Long) =
        ContactSample(MemoryMessage(id, id * 1000, "我", "发出消息$id"), true, null, null)

    private fun readyQueue(size: Int = ConversationQueue.MIN_THRESHOLD) =
        ConversationQueue().append(size.toLong(), (1L..size.toLong()).map { sample(it) }).flush()

    @Test fun compactionTrimsOnlyAutomaticFactsAndKeepsManualOnes() {
        val book = MemoryBook()
        val manual = manualFact("生日", 1000)
        book.facts[manual.key] = manual
        for (index in 1..25) {
            val fact = autoFact("话题$index", index * 1000L, index.toLong())
            book.facts[fact.key] = fact
        }

        book.compact(now = 100_000)

        assertEquals("手动记录生日", book.facts[manual.key]?.text)
        val autoLeft = book.facts.values.filter { !it.manual }
        assertEquals(MemoryBook.MAX_AUTO_PRIVATE_FACTS, autoLeft.size)
        assertEquals((6..25).map { "话题$it" }.toSet(), autoLeft.map { it.topic }.toSet())
    }

    @Test fun manualFactIsNeverOverwrittenByAutomaticLearning() {
        val book = MemoryBook()
        val manual = manualFact("居住地", 1000)
        book.facts[manual.key] = manual

        book.apply(listOf(MemoryChange(autoFact("居住地", 5000, 5))), emptyList())

        assertEquals("手动记录居住地", book.facts[manual.key]?.text)
        assertTrue(book.facts[manual.key]!!.manual)
    }

    @Test fun groupCompactionCapsEachMemberBeforeTheOverallBudget() {
        val book = MemoryBook()
        for (member in listOf("群成员 · 青", "群成员 · 白")) {
            for (index in 1..15) {
                val fact = autoFact("话题$index", index * 1000L + member.length, index.toLong(), member)
                book.facts[fact.key] = fact
            }
        }

        book.compact(now = 100_000, isGroup = true)

        val autoLeft = book.facts.values.filter { !it.manual }
        assertEquals(2 * MemoryBook.MAX_AUTO_GROUP_MEMBER_FACTS, autoLeft.size)
        for (member in listOf("群成员 · 青", "群成员 · 白")) {
            val topics = autoLeft.filter { it.speaker == member }.map { it.topic }.toSet()
            assertEquals((6..15).map { "话题$it" }.toSet(), topics)
        }
        assertTrue(autoLeft.size <= MemoryBook.MAX_AUTO_GROUP_FACTS)
    }

    @Test fun compactionEvictsOldSingleSourcesBeforeTwentyFiveRecentFactsAndKeepsManual() {
        val now = 100L * 24 * 60 * 60_000
        val day = 24 * 60 * 60_000L
        val recent = (1..25).map { autoFact("近期$it", now - (26 - it) * day, it.toLong()) }
        val stale = (1..10).map { autoFact("旧单条$it", now - (31 + it) * day, (100 + it).toLong()) }
        val manual = manualFact("永远保留", 1)
        val book = MemoryBook((recent + stale + manual).associateBy { it.key }.toMutableMap())
        book.compact(now)
        assertEquals(20, book.facts.values.count { !it.manual })
        assertTrue(stale.all { it.key !in book.facts })
        assertEquals(recent.takeLast(20).toSet(), book.facts.values.filterNot { it.manual }.toSet())
        assertEquals(manual, book.facts[manual.key])
    }

    @Test fun staleMultipleSourcesOutliveNewerStaleSingleSourcesAtEachGroupBudget() {
        val now = 100L * 24 * 60 * 60_000
        val day = 24 * 60 * 60_000L
        val supported = mutableListOf<MemoryFact>()
        val book = MemoryBook()
        for (member in 1..5) {
            val speaker = "群成员 · 成员$member"
            val strong = autoFact("长期偏好", now - 80 * day, member.toLong(), speaker).copy(support = 3)
            supported += strong
            book.facts[strong.key] = strong
            for (index in 1..10) {
                val single = autoFact("旧单条$index", now - 40 * day + index, (100 * member + index).toLong(), speaker)
                book.facts[single.key] = single
            }
        }
        book.compact(now, isGroup = true)
        assertEquals(MemoryBook.MAX_AUTO_GROUP_FACTS, book.facts.size)
        assertTrue(supported.all { book.facts[it.key] == it })
        assertTrue(book.facts.values.groupBy { it.speaker }.values.all { it.size <= MemoryBook.MAX_AUTO_GROUP_MEMBER_FACTS })
    }

    @Test fun staleSharedAgreementExpiresWhileManualAgreementStays() {
        val source = MemoryMessage(1, 1000, "我", "周六三点见？")
        val now = 1000L + MemoryBook.SHARED_TTL_MS + 1000L
        val stale = autoFact("周六见面", 1000, 2).copy(proposal = source)
        val manual = manualFact("周日见面", 1000).copy(proposal = source)
        val fresh = autoFact("下周见面", now - 1000, 3).copy(proposal = source)
        val book = MemoryBook(mutableMapOf(stale.key to stale, manual.key to manual, fresh.key to fresh))

        book.compact(now = now)

        assertNull(book.facts[stale.key])
        assertEquals("手动记录周日见面", book.facts[manual.key]?.text)
        assertEquals("自动记录下周见面", book.facts[fresh.key]?.text)
    }

    @Test fun fourConsecutiveFailuresPauseAutomaticRetryUntilManualFlush() {
        var queue = readyQueue()
        assertTrue(queue.ready(0))

        for (attempt in 1..3) {
            queue = queue.failed(1000, "网络错误")
            assertFalse("第 $attempt 次失败还不该熔断", queue.paused)
            assertEquals(attempt, queue.failures)
            assertFalse(queue.ready(1000))
        }

        queue = queue.failed(1000, "网络错误")

        assertTrue("第 4 次失败必须熔断", queue.paused)
        assertEquals(ConversationQueue.MAX_AUTO_FAILURES, queue.failures)
        assertEquals(Long.MAX_VALUE, queue.retryAt)
        assertTrue(queue.status.contains("已暂停自动重试"))
        assertFalse(queue.ready(Long.MAX_VALUE / 2))
        assertFalse(queue.hasAutoWork(ConversationQueue.MIN_THRESHOLD))
        // 再失败也不会把计数推高
        assertEquals(ConversationQueue.MAX_AUTO_FAILURES, queue.failed(2000, "网络错误").failures)
        // 用户点「立即整理」仍然能整理，并清除熔断计数
        val manual = queue.flush()
        assertFalse(manual.paused)
        assertEquals(0, manual.failures)
        assertTrue(manual.ready(1000))
    }

    @Test fun pauseSurvivesPersistenceSoARestartCannotBurnBudget() {
        var queue = readyQueue()
        repeat(ConversationQueue.MAX_AUTO_FAILURES) { queue = queue.failed(1000, "网络错误") }

        val restored = ConversationQueue.read(queue.json())

        assertTrue(restored.paused)
        assertEquals(Long.MAX_VALUE, restored.retryAt)
        assertFalse(restored.ready(Long.MAX_VALUE / 2))
        assertEquals(queue, restored)
    }

    @Test fun failuresBackOffExponentiallyAndCapAtOneHour() {
        val queue = readyQueue()
        assertEquals(61_000L, queue.failed(1000, "网络错误").retryAt)
        assertEquals(121_000L, queue.failed(1000, "网络错误").failed(1000, "网络错误").retryAt)
        assertEquals(241_000L, queue.failed(1000, "网络错误").failed(1000, "网络错误")
            .failed(1000, "网络错误").retryAt)
        assertTrue(queue.failed(1000, "网络错误").ready(61_000))
    }
}
