package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.FactFreshness
import dev.jev.wechatmood.memory.MemoryFact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactEditorProfileFiltersTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000L * day

    private fun fact(topic: String, id: Long, time: Long, manual: Boolean = false) =
        MemoryFact(topic, "内容$id", "原话$id", "对方", id, time, manual = manual)

    @Test fun groupsKeepTopicCountsAndNewestFirstOrder() {
        val newest = fact("饮食偏好", 3, now - day)
        val sameTimeNewerId = fact("饮食偏好", 4, now - day)
        val older = fact("饮食偏好", 1, now - 3 * day)
        val other = fact("作息习惯", 2, now - 2 * day)

        val groups = profileFactGroups(listOf(older, other, newest, sameTimeNewerId))

        assertEquals(listOf("饮食偏好", "作息习惯"), groups.map { it.topic })
        assertEquals(3, groups[0].facts.size)
        assertEquals(listOf(4L, 3L, 1L), groups[0].facts.map { it.messageId })
        assertEquals(listOf(2L), groups[1].facts.map { it.messageId })
    }

    @Test fun topicAndFreshnessFiltersCanBeCombinedAndAllRestoresSortedFacts() {
        val expired = fact("饮食偏好", 1, now - 180 * day)
        val fresh = fact("饮食偏好", 2, now - day)
        val confirmed = fact("作息习惯", 3, now - 180 * day, manual = true)
        val facts = listOf(expired, confirmed, fresh)

        assertEquals(listOf(2L, 1L), filterProfileFacts(facts, topic = "饮食偏好", now = now).map { it.messageId })
        assertEquals(listOf(1L), filterProfileFacts(
            facts, topic = "饮食偏好", freshness = FactFreshness.EXPIRED, now = now
        ).map { it.messageId })
        assertEquals(listOf(3L), filterProfileFacts(facts, freshness = FactFreshness.CONFIRMED, now = now).map { it.messageId })
        assertEquals(listOf(2L, 3L, 1L), filterProfileFacts(facts, now = now).map { it.messageId })
    }

    @Test fun profileKeepsPendingReviewAndEveryFactAction() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val profile = source.substringAfter("private fun profile").substringBefore("private inner class Editor")

        assertTrue(profile.contains("editor.showEvidence(\"查看依据\")"))
        assertTrue(profile.contains("editor.button(\"仍有效\")"))
        assertTrue(profile.contains("editor.button(\"删除\""))
        assertTrue(profile.contains("editor.button(\"确认写入\")"))
        assertTrue(profile.contains("editor.button(\"忽略\""))
        assertTrue(profile.contains("filterProfileFacts"))
        assertTrue(profile.contains("profileFactGroups"))
        assertTrue(profile.contains("editor.button(\"新增事实\")"))
        assertTrue(profile.contains("取消置顶"))
        assertTrue(profile.contains("important.isChecked"))
        assertTrue(profile.contains("longTerm.isChecked"))
    }
}
