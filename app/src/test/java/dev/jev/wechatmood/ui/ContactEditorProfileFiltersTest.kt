package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.FactFreshness
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.ProfileSource
import dev.jev.wechatmood.memory.UnconfirmedProfileFact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactEditorProfileFiltersTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000L * day

    private fun fact(topic: String, id: Long, time: Long, manual: Boolean = false) =
        MemoryFact(topic, "内容$id", "原话$id", "对方", id, time, manual = manual)

    private fun memberFact(topic: String, id: Long, time: Long, member: String) =
        fact(topic, id, time).copy(speaker = "群成员 · $member")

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
        assertTrue(profile.contains("important.checked"))
        assertTrue(profile.contains("longTerm.checked"))
    }

    @Test fun memberAggregationStripsPrefixAndCountsFactsPerMember() {
        val facts = listOf(
            memberFact("饮食偏好", 1, now - day, "小林"),
            memberFact("作息习惯", 2, now - 2 * day, "小林"),
            memberFact("居住地", 3, now - 3 * day, "小周"),
            fact("称呼", 4, now),
        )

        val members = profileFactMembers(facts)

        assertEquals(listOf("小林", "小周"), members.map { it.name })
        assertEquals(listOf(2, 1), members.map { it.count })
        assertEquals("饮食偏好（群成员 · 小林）", profileFactDisplayTopic(facts[0]))
        assertEquals("饮食偏好", profileFactDisplayTopic(facts[0], "群成员 · 小林"))
    }

    @Test fun oneToOneFactsDoNotCreateMemberFilterOptions() {
        assertTrue(profileFactMembers(listOf(fact("饮食偏好", 1, now), fact("作息习惯", 2, now))).isEmpty())
        assertTrue(profileFactMembers(emptyList()).isEmpty())
    }

    @Test fun wxidRemainsTheGroupFilterKeyWhileLocalNicknameIsShown() {
        val member = "wxid_member_1234"
        val saved = fact("居住地", 10, now).copy(speaker = "群成员 · $member", memberName = "阿青",
            wxid = member)
        val option = profileFactMembers(listOf(saved)).single()

        assertEquals("群成员 · $member", option.speaker)
        assertEquals("阿青 · $member", option.name)
        assertEquals("居住地（群成员 · 阿青 · $member）", profileFactDisplayTopic(saved))
    }

    @Test fun memberTopicAndFreshnessFiltersReturnTheirIntersection() {
        val ownExpired = memberFact("饮食偏好", 1, now - 200 * day, "小林")
        val ownFresh = memberFact("饮食偏好", 2, now - day, "小林")
        val other = memberFact("饮食偏好", 3, now - day, "小周")
        val otherTopic = memberFact("作息习惯", 4, now - day, "小林")

        assertEquals(listOf(2L), filterProfileFacts(
            listOf(ownExpired, ownFresh, other, otherTopic), topic = "饮食偏好",
            freshness = FactFreshness.FRESH, now = now, member = "群成员 · 小林",
        ).map { it.messageId })
        assertEquals(listOf(1L), filterProfileFacts(
            listOf(ownExpired, ownFresh, other), topic = "饮食偏好",
            freshness = FactFreshness.EXPIRED, now = now, member = "群成员 · 小林",
        ).map { it.messageId })
    }

    @Test fun pendingCandidatesUseSourceMembersAndKeepUncertainAttributionVisible() {
        val lins = UnconfirmedProfileFact("lin", "饮食偏好", "少放辣", setOf(11L))
        val mixed = UnconfirmedProfileFact("mixed", "饮食偏好", "有时吃辣", setOf(11L, 12L, 13L))
        val crossSubject = UnconfirmedProfileFact("cross", "饮食偏好", "归属不明", setOf(11L, 14L))
        val sources = listOf(
            ProfileSource(11, speaker = "群成员 · 小林"),
            ProfileSource(12, speaker = "群成员 · 小周"),
            ProfileSource(14, speaker = "我"),
        )

        val linMembers = profileCandidateMembers(lins, sources)
        val mixedMembers = profileCandidateMembers(mixed, sources)
        val crossMembers = profileCandidateMembers(crossSubject, sources)

        assertTrue(linMembers.matches("群成员 · 小林"))
        assertEquals("依据成员：小林", linMembers.label)
        assertTrue(mixedMembers.matches("群成员 · 小林"))
        assertTrue(mixedMembers.matches("群成员 · 小周"))
        assertEquals(setOf("群成员 · 小林", "群成员 · 小周"), mixedMembers.speakers)
        assertTrue(mixedMembers.incomplete)
        assertTrue(mixedMembers.label.contains("归属待核对"))
        assertTrue(crossMembers.incomplete)
        assertTrue(crossMembers.matches("群成员 · 小林"))
        val unreadable = profileCandidateMembers(lins, emptyList())
        assertTrue(unreadable.matches("群成员 · 小林"))
        assertTrue(unreadable.label.contains("未找到明确成员"))
    }

    @Test fun filteredProfileRetainsFactActionsAndPendingReviewActions() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val profile = source.substringAfter("private fun profile").substringBefore("private inner class Editor")

        assertTrue(profile.contains("selectedMember"))
        assertTrue(profile.contains("filterProfileFacts(currentFacts, selectedTopic, selectedFreshness, member = selectedMember)"))
        assertTrue(profile.contains("editor.button(\"编辑\")") || profile.contains("editor.input(fact.text"))
        assertTrue(profile.contains("editor.button(\"删除\""))
        assertTrue(profile.contains("editor.button(\"仍有效\")"))
        assertTrue(profile.contains("editor.button(\"查看依据\")"))
        assertTrue(profile.contains("editor.button(\"确认写入\")"))
        assertTrue(profile.contains("editor.button(\"忽略\""))
        assertTrue(profile.contains("editor.readCandidateMembers(unconfirmed)"))
        assertTrue(profile.contains("fact.origins.map { it.label }"))
    }

    @Test fun flagChipsKeepTheirStateAndActionButtonsWrapWithoutReusingLabels() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val profile = source.substringAfter("private fun profile").substringBefore("private inner class Editor")

        assertFalse(profile.contains("CheckBox("))
        assertTrue(profile.contains("ProfileFlagToggle(editor.context, \"重要\""))
        assertTrue(profile.contains("ProfileFlagToggle(editor.context, \"长期有效\""))
        assertTrue(profile.contains("important.checked"))
        assertTrue(profile.contains("longTerm.checked"))
        assertTrue(profile.contains("putBoolean(\"important\", addImportant.checked)"))
        assertTrue(profile.contains("putBoolean(\"longTerm\", addLongTerm.checked)"))
        assertTrue(profile.contains("actionButtons.chunked(3)"))
        assertTrue(profile.contains("ViewGroup.LayoutParams.WRAP_CONTENT"))
        assertFalse(profile.contains("setSingleLine(true)"))
        assertTrue(source.contains("val label: TextView get() = header"))
        assertEquals(1, Regex("view\\.addView\\(header\\)").findAll(profile).count())
        assertFalse(profile.contains("addView(row.label)"))
    }
}
