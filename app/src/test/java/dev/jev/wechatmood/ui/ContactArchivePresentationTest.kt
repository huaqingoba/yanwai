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

    private fun voiceRecord(key: String, label: String, rawName: String, talker: String) =
        MemoryContactSummary(key, label, "account", talker, rawName, 0, 0, 0, "", "", 0,
            hasSupplement = false, captureEnabled = false, group = false, notice = "", previewId = "")
}
