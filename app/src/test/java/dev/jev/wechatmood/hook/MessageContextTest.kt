package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class MessageContextTest {
    @Test fun `descriptive messages enter analysis context while system rows are neither text nor media`() {
        val rows = listOf(
            message("<msg><appmsg><type>5</type><title>event</title><des>Friday</des></appmsg></msg>", type = 49),
            message("system event", type = 10000),
            message("private image path", type = 3),
            message("target"),
        )
        val input = MessageContext.collect(rows.last(), rows.lastIndex) { rows[it] }!!
        assertEquals(listOf("[\u94fe\u63a5] event \u00b7 Friday"), input.context.map { it.text })
        assertEquals(1, input.coverage.omittedMedia)
    }

    private fun message(text: String, sent: Int = 0, talker: String = "friend", type: Int = 1) =
        MessageMetadata(type, sent, text, talker)

    @Test fun `collects preceding text in chronological order including both speakers`() {
        val rows = (0..14).map { message("message-$it", it % 2) }
        val visited = mutableListOf<Int>()
        val result = MessageContext.collect(rows[12], 12) { visited += it; rows[it] }!!
        assertEquals((11 downTo 0).toList(), visited)
        assertEquals((0..11).map { "message-$it" }, result.context.map { it.text })
        assertEquals(listOf("对方", "我"), result.context.take(2).map { it.speaker })
        assertEquals("message-12", result.text)
    }

    @Test fun `filters foreign conversations media long text and unknown directions`() {
        val rows = listOf(message("自己前文", 1), message("其他会话", talker = "other"),
            message("图片", type = 3), message("长".repeat(1001)), message("未知", 2),
            message("有效前文"), message("当前"))
        val result = MessageContext.collect(rows.last(), rows.lastIndex) { rows[it] }!!
        assertEquals(listOf("自己前文", "有效前文"), result.context.map { it.text })
    }

    @Test fun `missing or failed adapter items yield partial history without blocking target`() {
        val result = MessageContext.collect(message("当前"), 3) {
            when (it) { 0 -> null; 1 -> error("unavailable"); else -> message("已有前文") }
        }!!
        assertEquals(listOf("已有前文"), result.context.map { it.text })
        assertTrue(MessageContext.collect(message("第一条"), 0) { error("must not read") }!!.context.isEmpty())
    }

    @Test fun `collects bounded context on both sides and ignores unavailable or foreign rows`() {
        val rows = listOf(message("较早"), message("目标前"), message("目标"),
            message("另一会话", talker = "other"), message("目标后"), message("最晚"))
        val result = MessageContext.collect(rows[2], 2, before = 2, after = 2,
            itemCount = rows.size) { rows.getOrNull(it) }!!
        assertEquals(listOf("较早", "目标前", "目标后", "最晚"), result.context.map { it.text })
        assertEquals(listOf(false, false, true, true), result.context.map { it.isAfterTarget })
        assertEquals(5, result.coverage.scanned)
        assertEquals(1, result.coverage.unavailable)
        assertEquals("目标", result.text)
    }

    @Test fun `disabled context performs no adapter reads and zero counts omit both directions`() {
        var reads = 0
        val disabled = MessageContext.collect(message("目标"), 3,
            contextEnabled = false, before = 24, after = 3, itemCount = 10) { reads++; error("must not read") }!!
        assertTrue(disabled.context.isEmpty())
        assertEquals(0, disabled.coverage.scanned)
        assertEquals(0, reads)
        val noContext = MessageContext.collect(message("目标"), 3,
            before = 0, after = 0, itemCount = 10) { reads++; message("历史") }!!
        assertTrue(noContext.context.isEmpty())
        assertEquals(0, reads)
    }

    @Test fun `after side stops at adapter boundary and rejects time inversion`() {
        val rows = listOf(
            MessageMetadata(1, 0, "目标", "friend", 1, 3000),
            MessageMetadata(1, 0, "时间倒挂", "friend", 2, 2000),
            MessageMetadata(1, 0, "之后", "friend", 3, 4000),
        )
        val result = MessageContext.collect(rows[0], 0, before = 0, after = 5,
            itemCount = rows.size) { rows.getOrNull(it) }!!
        assertEquals(listOf("之后"), result.context.map { it.text })
        assertEquals(1, result.coverage.invalidTime)
        assertEquals(2, result.coverage.scanned)
    }

    @Test fun `outgoing and oversized targets never read history`() {
        assertNull(MessageContext.collect(message("我方消息", 1), 10) { error("must not read") })
        assertNull(MessageContext.collect(message("长".repeat(1001)), 10) { error("must not read") })
    }

    @Test fun `group participants stay distinguishable and outgoing colon is preserved`() {
        val rows = listOf(message("alice:\n你好", talker = "g@chatroom"),
            message("备注:\n保留", 1, "g@chatroom"))
        val result = MessageContext.collect(message("bob:\n好的", talker = "g@chatroom"), 2) { rows[it] }!!
        assertEquals(listOf("alice", "我"), result.context.map { it.speaker })
        assertEquals(listOf("你好", "备注:\n保留"), result.context.map { it.text })
        assertEquals("bob", result.speaker)
        assertEquals("好的", result.text)
    }
}
