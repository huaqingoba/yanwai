package dev.jev.wechatmood.memory

import dev.jev.wechatmood.hook.MessageMetadata
import org.junit.Assert.*
import org.junit.Test

/** 采集入口的准入规则：只收本人/对方的纯文字，图片、语音和系统消息一律不进队列。 */
class VisibleChatCaptureTest {
    private val talker = "wxid_a"
    private fun message(type: Int = 1, isSend: Int = 0, content: String = "周末去哪", serverId: Long = 0) =
        MessageMetadata(type, isSend, content, talker, 10, 1_700_000_000_000L, "", serverId)

    @Test fun `only plain text from this conversation is recordable`() {
        assertTrue(VisibleChatCapture.recordable(message(), talker))
        // 本人发出的文字需要 msgSvrId 才确认已经落地（与 2.33 一致）。
        assertFalse(VisibleChatCapture.recordable(message(isSend = 1), talker))
        assertTrue(VisibleChatCapture.recordable(message(isSend = 1, serverId = 998), talker))
        // 跳过：图片、语音、空白文字、别的会话、没有 id/时间的消息。
        assertFalse(VisibleChatCapture.recordable(message(type = 3, content = "<img/>"), talker))
        assertFalse(VisibleChatCapture.recordable(message(type = 34, content = ""), talker))
        assertFalse(VisibleChatCapture.recordable(message(content = "   "), talker))
        assertFalse(VisibleChatCapture.recordable(message(), "wxid_b"))
        assertFalse(VisibleChatCapture.recordable(message().copy(messageId = 0), talker))
        assertFalse(VisibleChatCapture.recordable(message().copy(createdAt = 0), talker))
    }
}
