package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.MemoryContactSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactArchivePresentationTest {
    @Test fun aggregatesFactsAndPersonalStyleByContactAndOmitsEmptyContacts() {
        val archives = ContactArchivePresentation.aggregate(listOf(
            ArchiveContactSource("contact-a", "备注名", "原名", "wxid_alpha",
                listOf(ArchiveFact("偏好", "喜欢清淡饮食")), ""),
            ArchiveContactSource("contact-a", "", "", "",
                listOf(ArchiveFact("计划", "周末见面")), "说话简短，常用句号。"),
            ArchiveContactSource("contact-b", "", "", "wxid_beta", emptyList(), " "),
            ArchiveContactSource("contact-c", "只有口吻", "", "wxid_gamma", emptyList(), "会先回应情绪。"),
        ))

        assertEquals(listOf("contact-a", "contact-c"), archives.map { it.key })
        val first = archives.first()
        assertEquals("备注名", first.displayName)
        assertEquals("原名", first.rawName)
        assertEquals("wxid_alpha", first.wxid)
        assertEquals(listOf("喜欢清淡饮食", "周末见面"), first.facts.map { it.text })
        assertEquals("说话简短，常用句号。", first.personalStyle)
        assertTrue(archives.last().facts.isEmpty())
    }

    @Test fun searchMatchesDisplayNameOriginalNameAndWxidCaseInsensitively() {
        val entries = ContactArchivePresentation.aggregate(listOf(
            ArchiveContactSource("a", "备注：小林", "林晓", "wxid_linxiao", listOf(ArchiveFact("习惯", "早睡")), ""),
            ArchiveContactSource("b", "同事", "周然", "wxid_zhou", emptyList(), "表达直接。"),
        ))

        assertEquals(listOf("a"), ContactArchivePresentation.filter(entries, "  小林 ").map { it.key })
        assertEquals(listOf("a"), ContactArchivePresentation.filter(entries, "林晓").map { it.key })
        assertEquals(listOf("a"), ContactArchivePresentation.filter(entries, "WXID_LINXIAO").map { it.key })
        assertEquals(listOf("b"), ContactArchivePresentation.filter(entries, "周然").map { it.key })
        assertEquals(entries, ContactArchivePresentation.filter(entries, "  "))
        assertTrue(ContactArchivePresentation.filter(entries, "不存在").isEmpty())
    }

    @Test fun oneArchiveQueryFiltersVoiceRowsAndContactArchivesWithTheSameNameRules() {
        val archives = ContactArchivePresentation.aggregate(listOf(
            ArchiveContactSource("a", "备注：小林", "林晓", "wxid_linxiao", listOf(ArchiveFact("习惯", "早睡")), "说话简短。"),
            ArchiveContactSource("b", "同事", "周然", "wxid_zhou", listOf(ArchiveFact("计划", "周末见面")), "表达直接。"),
        ))
        val voices = listOf(
            voiceRecord("a", "备注：小林", "林晓", "wxid_linxiao"),
            voiceRecord("b", "同事", "周然", "wxid_zhou"),
        )

        val byName = " 林晓 "
        assertEquals(listOf("a"), VoiceProfilePresentation.filter(voices, byName).map { it.key })
        assertEquals(listOf("a"), ContactArchivePresentation.filter(archives, byName).map { it.key })

        val byUppercaseWxid = " WXID_LINXIAO "
        assertEquals(listOf("a"), VoiceProfilePresentation.filter(voices, byUppercaseWxid).map { it.key })
        assertEquals(listOf("a"), ContactArchivePresentation.filter(archives, byUppercaseWxid).map { it.key })

        assertEquals(emptyList<String>(), VoiceProfilePresentation.filter(voices, "没有这个人").map { it.key })
        assertEquals(emptyList<String>(), ContactArchivePresentation.filter(archives, "没有这个人").map { it.key })
        assertEquals(listOf("a", "b"), VoiceProfilePresentation.filter(voices, "  ").map { it.key })
        assertEquals(listOf("a", "b"), ContactArchivePresentation.filter(archives, "  ").map { it.key })
    }

    @Test fun recentSortKeepsFavoritesFirstAndUnknownTimesStableAtTheEnd() {
        val entries = listOf(
            archive("old", "旧联系人", 20),
            archive("unknown-1", "无时间甲", 0),
            archive("new", "新联系人", 90),
            archive("unknown-2", "无时间乙", 0),
            archive("favorite-old", "收藏旧联系人", 10),
        )

        assertEquals(listOf("favorite-old", "new", "old", "unknown-1", "unknown-2"),
            ContactArchivePresentation.sort(entries, setOf("favorite-old")).map { it.key })
        assertEquals(listOf("favorite-old", "old", "unknown-1", "new", "unknown-2"),
            ContactArchivePresentation.sort(entries, setOf("favorite-old"), ArchiveSortMode.DEFAULT).map { it.key })
    }

    @Test fun categoryChoicesAndFilteringKeepOnlyMatchingFactsAndContacts() {
        val entries = listOf(
            contact("a", "小林", ArchiveFact("偏好", "喜欢清淡饮食"), ArchiveFact("计划", "周末见面")),
            contact("b", "周然", ArchiveFact("偏好", "喜欢徒步")),
            contact("c", "赵宁", ArchiveFact("", "没有类别")),
        )

        assertEquals(listOf("偏好", "计划"), ContactArchivePresentation.categories(entries))
        val filtered = ContactArchivePresentation.filterByCategory(entries, " 偏好 ")
        assertEquals(listOf("a", "b"), filtered.map { it.key })
        assertEquals(listOf("偏好"), filtered.flatMap { it.facts }.map { it.topic }.distinct())
        assertEquals(entries, ContactArchivePresentation.filterByCategory(entries, null))
        assertTrue(ContactArchivePresentation.filterByCategory(entries, "不存在").isEmpty())
    }

    @Test fun factSearchFindsTopicAndTextAndInitialGroupsPreserveFavoriteOrder() {
        val entries = listOf(
            contact("fav", "林晓", ArchiveFact("偏好", "喜欢咖啡")),
            contact("latin", "alice", ArchiveFact("工作", "设计师")),
            contact("other", "王然", ArchiveFact("计划", "旅行")),
            contact("symbol", "#小李", ArchiveFact("标记", "用于测试")),
        )

        assertEquals(listOf("fav"), ContactArchivePresentation.filter(entries, "咖啡").map { it.key })
        assertEquals(listOf("fav"), ContactArchivePresentation.filter(entries, "偏好").map { it.key })
        assertEquals(listOf("林", "A", "王", "#"),
            ContactArchivePresentation.groupByInitial(entries).map { it.initial })
        assertEquals(listOf("fav"), ContactArchivePresentation.groupByInitial(entries).first().contacts.map { it.key })
    }

    @Test fun collapsedFactSummaryTruncatesAndHighlightRangesTreatQueryAsLiteral() {
        val entry = contact("a", "示例", ArchiveFact("偏好", "a.b 喜欢咖啡，a.b"))
        assertEquals("偏好：a.b 喜欢咖啡，a.b", ContactArchivePresentation.factSummary(entry))
        assertEquals("偏好：a.b 喜欢咖…", ContactArchivePresentation.factSummary(entry, 10))
        assertEquals(listOf(0..2, 9..11), ContactArchivePresentation.highlightRanges("A.B 喜欢咖啡，a.b", "a.b"))
        assertTrue(ContactArchivePresentation.highlightRanges("没有匹配", "a.b").isEmpty())
    }

    private fun archive(key: String, name: String, updatedAt: Long) = ArchiveContact(
        key, name, name, name, key, emptyList(), "", updatedAt,
    )

    private fun contact(key: String, name: String, vararg facts: ArchiveFact) = ArchiveContact(
        key, name, name, name, key, facts.toList(), "",
    )

    private fun voiceRecord(key: String, label: String, rawName: String, talker: String) =
        MemoryContactSummary(key, label, "account", talker, rawName, 0, 0, 0, "", "", 0,
            hasSupplement = false, captureEnabled = false, group = false, notice = "", previewId = "")
}
