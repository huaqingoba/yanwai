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

    @Test fun memberOptionsRetainAKnownNicknameWhenTheNewestFactHasNoLabel() {
        val speaker = "群成员 · wxid_lin"
        val named = fact("居住地", 1, now - day).copy(speaker = speaker, memberName = "小林")
        val unlabeled = fact("饮食偏好", 2, now).copy(speaker = speaker)

        val member = profileFactMembers(listOf(named, unlabeled)).single()

        assertEquals("小林 · wxid_lin", member.name)
        assertEquals(2, member.count)
        assertTrue(profileMemberQueryMatches("小林", member.name, unlabeled.speaker, false))
    }

    @Test fun nicknameQueryIntersectsMemberTopicAndFreshnessFilters() {
        val lin = "群成员 · wxid_lin"
        val zhou = "群成员 · wxid_zhou"
        val facts = listOf(
            fact("饮食偏好", 1, now - day).copy(speaker = lin, memberName = "小林"),
            fact("饮食偏好", 2, now - day).copy(speaker = zhou, memberName = "小周"),
            fact("作息习惯", 3, now - day).copy(speaker = lin, memberName = "小林"),
            fact("饮食偏好", 4, now - 200 * day).copy(speaker = lin, memberName = "小林"),
        )
        val selected = filterProfileFacts(facts, "饮食偏好", FactFreshness.FRESH, now, lin)

        assertEquals(listOf(1L), selected.filter {
            profileMemberQueryMatches("小林", it.memberName, it.speaker, false)
        }.map { it.messageId })
        assertTrue(selected.none { profileMemberQueryMatches("小周", it.memberName, it.speaker, false) })
        assertEquals(listOf(1L), selected.filter {
            profileMemberQueryMatches("xidln", it.memberName, it.speaker, true)
        }.map { it.messageId })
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

    @Test fun memberSearchKeepsInputsOutsideRebuiltChipsAndShowsVisibleCounts() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val profile = source.substringAfter("private fun profile").substringBefore("private inner class Editor")
        val rebuild = profile.substringAfter("fun rebuildFilters()").substringBefore("refreshRows = {")

        assertTrue(profile.contains("var memberQuery = \"\""))
        assertTrue(profile.contains("var fuzzy = false"))
        assertTrue(profile.contains("搜索成员昵称 / wxid"))
        assertTrue(profile.contains("模糊搜索"))
        assertTrue(profile.contains("editor.body.addView(memberSearch)"))
        assertTrue(profile.contains("memberSearchInput.doAfterTextChanged"))
        assertTrue(profile.contains("fuzzySwitch.setOnCheckedChangeListener"))
        assertTrue(profile.contains("profileMemberQueryMatches(memberQuery"))
        assertTrue(profile.contains("matches(selectedMember, memberQuery, fuzzy, memberNames)"))
        assertTrue(profile.contains("当前显示 $"))
        assertTrue(rebuild.contains("filterBar.removeAllViews()"))
        assertFalse(rebuild.contains("memberSearch"))
        assertFalse(rebuild.contains("EditText("))
        assertFalse(profile.contains("memberSearchInput.setText("))
    }


    @Test fun oneClickConfirmationIsVisibleInEmbeddedAndDialogEditorsAndUsesTheBatchRoute() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val profile = source.substringAfter("private fun profile").substringBefore("private inner class Editor")
        val storage = java.io.File("src/main/java/dev/jev/wechatmood/memory/MemoryStorage.kt").readText()
        val provider = java.io.File("src/main/java/dev/jev/wechatmood/core/SettingsProvider.kt").readText()

        assertTrue(profile.contains("val reviewAll = editor.button(\"一键写入\") { confirmVisible() }.also(review::addView)"))
        assertFalse(profile.contains("if (editor.isEmbedded)"))
        assertTrue(profile.contains("reviewAll.visibility = if (visibleCount == 0) View.GONE else View.VISIBLE"))
        assertTrue(profile.contains("visibleCandidates()"))
        assertTrue(profile.contains("editor.confirm(\"一键写入 \${selected.size} 条待确认档案？\""))
        assertTrue(profile.contains("request(\"memory_profile_review_all\""))
        assertTrue(profile.contains("removeReviewed(candidate)"))
        assertTrue(profile.contains("(confirmed + failures.keys).toSet() == selected.map { it.key }.toSet()"))
        assertTrue(storage.contains("\"memory_profile_review_all\" ->"))
        assertTrue(provider.contains("\"memory_profile_review_all\""))
    }

    @Test fun embeddedConfirmationUsesActivityAndHostWritesCarryTheConversationIdentity() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/ui/ContactEditorUi.kt").readText()
        val editor = source.substringAfter("private inner class Editor")
        assertTrue(editor.contains("val context get() = window?.context ?: activity"))
        assertTrue(editor.contains("val isShowing get() = !closed && (window?.isShowing ?: current())"))
        val confirm = editor.substringAfter("fun confirm(").substringBefore("private fun enable(")
        assertTrue(confirm.contains("AppDialog.builder(context, destructive)"))
        assertTrue(confirm.contains("if (isShowing && current()) confirmed()"))
        assertFalse(confirm.contains("window?.isShowing"))
        assertTrue(editor.contains("enable(body, false)"))
        assertTrue(editor.contains("enable(body, true)"))
        assertTrue(editor.contains("PanelColor.alpha(panelStyle.theme.soft, 0.10f)"))
        assertFalse(editor.contains("shape(Color.WHITE, Color.WHITE)"))
        val host = java.io.File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerLearningController.kt").readText()
        assertTrue(host.contains("SettingsTransport.call(activity, method, owner.account, extras)"))
        assertTrue(host.contains("putString(\"talker\", owner.talker); putString(\"track\", track.name)"))
        assertTrue(host.contains("args.putAll(memoryArgs(track))"))
        assertTrue(host.contains("withContext(Dispatchers.IO) { memoryCall(method, args) }"))
        assertTrue(host.contains("editor.show(track, title, embedded = content)"))
        val route = java.io.File("src/main/java/dev/jev/wechatmood/core/SettingsTransportRoute.kt").readText()
        assertTrue(route.contains("\"memory_profile_review\""))
        assertTrue(route.contains("\"memory_profile_review_all\""))
    }

}
