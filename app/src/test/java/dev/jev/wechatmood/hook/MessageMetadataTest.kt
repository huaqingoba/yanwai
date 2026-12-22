package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class MessageMetadataTest {
    @Test fun `over 1000 characters are skipped rather than truncated`() {
        assertEquals(1000, MessageMetadata(1, 0, "好".repeat(1000), "friend").incomingText()?.length)
        assertNull(MessageMetadata(1, 0, "好".repeat(1001), "friend").incomingText())
        assertNotNull(MessageMetadata(1, 0, "😀".repeat(1000), "friend").incomingText())
        assertNull(MessageMetadata(1, 0, "😀".repeat(1001), "friend").incomingText())
    }
    @Test fun `length limit counts surrounding whitespace before normalization`() {
        assertNull(MessageMetadata(1, 0, " ".repeat(1000) + "好", "friend").incomingText())
        assertEquals("好", MessageMetadata(1, 0, " 好 ", "friend").incomingText())
    }
    open class Fields(
        @JvmField val field_type: Int = 1,
        @JvmField val field_isSend: Int = 0,
        @JvmField val field_content: String? = "你好",
        @JvmField val field_talker: String? = "friend",
    )
    class Inherited : Fields(field_content = "12:30")
    class Timed : Fields() {
        @JvmField val field_createTime = 1700000000000L
        @JvmField val field_msgId = 42L
    }
    @Test fun `reply metadata reads host timestamps and message identity`() {
        val message = MessageMetadata.read(Timed())!!
        assertEquals(1700000000000L, message.createdAt)
        assertEquals(42L, message.messageId)
        assertEquals(0L, MessageMetadata.read(Fields())!!.createdAt)
    }
    @Test fun `long incoming text remains a reply target without enabling removed classification`() {
        val message = MessageMetadata(1, 0, "长".repeat(3000), "friend", 42)
        assertNull(message.incomingText())
        assertTrue(message.isReplyTarget())
        assertFalse(message.copy(isSend = 1).isReplyTarget())
        assertTrue(message.copy(type = 43).isReplyTarget())
        assertFalse(message.copy(messageId = 0).isReplyTarget())
    }

    @Test fun `read inherited message fields and preserve time-like text`() {
        assertEquals("12:30", MessageMetadata.read(Inherited())?.incomingText())
    }
    @Test fun `unreadable media and system types do not become text`() {
        listOf(3, 34, 822083633, 1090519089, 10000, 10002, 0).forEach {
            assertNull("type=$it", MessageMetadata.read(Fields(it, field_content = "今晚见.pdf"))?.incomingText())
        }
    }
    @Test fun `our own messages and unknown direction are skipped`() {
        listOf(1, 2, -1).forEach { assertNull(MessageMetadata.read(Fields(field_isSend = it))?.incomingText()) }
    }
    @Test fun `group sender prefix is excluded`() {
        assertEquals("你好\n明天见", MessageMetadata.read(Fields(field_talker = "group@chatroom",
            field_content = "wxid_sender:\n你好\n明天见"))?.incomingText())
    }
    @Test fun `private chat colon and bracket text are retained`() {
        assertEquals("[好的]", MessageMetadata.read(Fields(field_content = "[好的]"))?.incomingText())
        assertEquals("备注:\n你好", MessageMetadata.read(Fields(field_content = "备注:\n你好"))?.incomingText())
    }
    @Test fun `unrecognized item and absent content fail closed`() {
        assertNull(MessageMetadata.read(Any()))
        assertNull(MessageMetadata.read(null))
        assertNull(MessageMetadata.read(Fields(field_content = null))?.incomingText())
        assertNull(MessageMetadata.read(Fields(field_content = "  "))?.incomingText())
    }
    @Test fun `missing conversation identity fails closed`() {
        assertNull(MessageMetadata.read(Fields(field_talker = null))?.incomingText())
    }

    @Test fun descriptiveCardsEnterAnalysisAndReplyWithoutChangingGroupSpeakers() {
        val fixtures = listOf(
            MessageMetadata(43, 0, "<msg><videomsg playlength=\"12\" /></msg>", "friend", 43) to "[\u89c6\u9891] 12\u79d2",
            MessageMetadata(42, 0, "<msg nickname=\"\u5c0f\u738b\" username=\"wxid_wang\" />", "friend", 42) to "[\u540d\u7247] \u5c0f\u738b",
            MessageMetadata(49, 0, "<msg><appmsg><type>33</type><title>\u5c0f\u7a0b\u5e8f</title></appmsg></msg>", "friend", 49) to "[\u5c0f\u7a0b\u5e8f] \u5c0f\u7a0b\u5e8f",
            MessageMetadata(62, 0, "<msg><videomsg playlength=\"5\" /></msg>", "friend", 62) to "[\u77ed\u89c6\u9891] 5\u79d2",
            MessageMetadata(50, 0, "", "friend", 50) to "[\u97f3\u89c6\u9891\u901a\u8bdd]",
            MessageMetadata(47, 0, "", "friend", 47) to "[\u8868\u60c5]",
        )
        for ((message, expected) in fixtures) {
            assertTrue("type=${message.type}", message.isAnalysisContent())
            assertNull("type=${message.type}", message.plainText())
            assertEquals(expected, message.analysisText())
            assertEquals(expected, message.incomingText())
            assertTrue(message.isReplyTarget())
        }
        val group = MessageMetadata(42, 0, "alice:\n<msg nickname=\"\u5c0f\u738b\" />", "g@chatroom", 70)
        assertEquals("alice", group.speaker())
        assertEquals("[\u540d\u7247] \u5c0f\u738b", group.analysisText())
    }

    @Test fun allRequestedAppSubtypesAreAnalysisAndReplyTargets() {
        for ((subtype, category) in listOf(
            5 to "[\u94fe\u63a5]",
            6 to "[\u6587\u4ef6]",
            33 to "[\u5c0f\u7a0b\u5e8f]",
            36 to "[\u5c0f\u7a0b\u5e8f]",
        )) {
            val content = "<msg><appmsg><title>title</title><type>$subtype</type></appmsg></msg>"
            val message = MessageMetadata(49, 0, content, "friend", 49)
            assertTrue("subtype=$subtype", message.isAnalysisContent())
            assertEquals("$category title", message.analysisText())
            assertTrue("subtype=$subtype", message.isReplyTarget())
        }
    }

    @Test fun mediaPlaceholdersDoNotReplaceVisualAnalysisAndSystemNoiseIsIgnored() {
        val sticker = MessageMetadata(47, 0, "", "friend", 47)
        assertNotNull(sticker.imageKey)
        assertTrue(sticker.imageIsEmoji)
        assertEquals("[\u8868\u60c5]", sticker.analysisText())
        for (type in listOf(10000, 10002)) {
            val system = MessageMetadata(type, 0, "system event", "friend", type.toLong())
            assertFalse(system.isAnalysisContent())
            assertNull(system.analysisText())
            assertFalse(system.isReplyTarget())
            assertFalse(system.isOmittedMedia())
        }
    }

    @Test fun recognizedSystemNoticesReplaceTheOldShortPlaceholder() {
        val pat = MessageMetadata(10000, 0,
            "<sysmsg type=\"pat\"><pat><fromusername>A</fromusername><pattedusername>B</pattedusername></pat></sysmsg>",
            "friend", 77)
        assertTrue(pat.isAnalysisContent())
        assertEquals("[拍一拍] A 拍了拍 B", pat.analysisText())
        assertTrue(pat.isReplyTarget())
        val revoke = MessageMetadata(10002, 0,
            "<sysmsg type=\"revokemsg\"><revokemsg><replacemsg>你撤回了一条消息</replacemsg></revokemsg></sysmsg>",
            "friend", 78)
        assertEquals("[撤回] 你撤回了一条消息", revoke.incomingText())
    }

    @Test fun incomingPicturesStickersAndStandaloneEmojiExposeBothTargets() {
        val base = MessageMetadata(3, 0, "<media>private-token</media>", "friend", 42, 1000)
        val incoming = listOf(base, base.copy(type = 47, content = "")) +
            listOf("🙂", "👩🏽‍💻", "🇨🇳", "1️⃣", "❤️", "[捂脸][旺柴]").map { base.copy(type = 1, content = it) }
        for (row in incoming) {
            assertTrue(row.isReplyTarget())
            val input = MessageContext.collect(row, 0) { null }!!
            assertNotNull(input.imageKey)
            assertFalse(input.text.contains("private-token"))
            assertNull(row.copy(isSend = 1).imageKey)
            assertFalse(row.copy(isSend = 1).isReplyTarget())
            assertFalse(row.copy(messageId = 0).isReplyTarget())
        }
        val group = base.copy(type = 1, talker = "g@chatroom", content = "bob:\n👋")
        assertNotNull(group.imageKey)
        assertEquals("bob", group.speaker())
        for (text in listOf("明天见🙂", "1", "#", "[合同]", "[捂脸] 好吧")) {
            val input = MessageContext.collect(base.copy(type = 1, content = text), 0) { null }!!
            assertNull(input.imageKey)
            assertEquals(text, input.text)
        }
    }
}
