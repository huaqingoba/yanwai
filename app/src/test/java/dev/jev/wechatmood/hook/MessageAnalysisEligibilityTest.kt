package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyFocusRange
import dev.jev.wechatmood.reply.ReplyFocusWindow
import dev.jev.wechatmood.reply.ReplyHistory
import dev.jev.wechatmood.reply.ReplyMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageAnalysisEligibilityTest {
    private data class Fixture(val row: MessageMetadata, val prefix: String)

    private fun fixtures() = listOf(
        Fixture(MessageMetadata(48, 0,
            "<msg><location x=\"116.397\" y=\"39.917\" label=\"北京公园\" /></msg>", "friend", 480, 4800), "[位置]"),
        Fixture(MessageMetadata(43, 0, "<msg><videomsg playlength=\"12\" /></msg>", "friend", 430, 4300), "[视频]"),
        Fixture(MessageMetadata(42, 0, "<msg nickname=\"小王\" />", "friend", 420, 4200), "[名片]"),
        Fixture(MessageMetadata(49, 0, "<msg><appmsg><type>5</type><title>网页</title></appmsg></msg>", "friend", 495, 4950), "[链接]"),
        Fixture(MessageMetadata(49, 0, "<msg><appmsg><type>6</type><title>文件.pdf</title></appmsg></msg>", "friend", 496, 4960), "[文件]"),
        Fixture(MessageMetadata(49, 0, "<msg><appmsg><type>33</type><title>小程序</title></appmsg></msg>", "friend", 4933, 49330), "[小程序]"),
        Fixture(MessageMetadata(49, 0, "<msg><appmsg><type>36</type><title>另一个小程序</title></appmsg></msg>", "friend", 4936, 49360), "[小程序]"),
        Fixture(MessageMetadata(62, 0, "<msg><videomsg playlength=\"5\" /></msg>", "friend", 620, 6200), "[短视频]"),
    )

    @Test fun `non-text message kinds produce standalone analysis and focused reply evidence`() {
        for ((row, prefix) in fixtures()) {
            assertTrue("type=${row.type}", row.isAnalysisContent())
            val input = MessageContext.collect(row, 0) { error("first row has no history") }
            assertNotNull("type=${row.type}", input)
            val analysis = requireNotNull(input)
            assertTrue("type=${row.type} text=${analysis.text}", analysis.text.startsWith(prefix))
            assertTrue("type=${row.type}", row.isReplyTarget())
            assertEquals(analysis.text, ReplyHistory.message(row)?.text)

            val history = ReplyContext.collect(row.talker, listOf(row))
            assertEquals(analysis.text, history.messages.single().text)
            val window = ReplyFocusWindow(row.messageId, ReplyFocusRange(0, 0))
            val live = ReplyContext(row.talker, listOf(ReplyMessage(row.messageId, row.speaker(), row.createdAt, analysis.text)),
                focusWindow = window)
            val focused = ReplyContext.collectFocused(row.talker, emptyList(), row, emptyList(), window, live)
            assertNull("type=${row.type}", focused.historyFailure)
            assertEquals(analysis.text, focused.messages.single().text)
        }
    }

    @Test fun `automatic scan candidates keep text voice and image kinds while cards require selection`() {
        for (type in listOf(1, 3, 34)) {
            assertTrue("type=$type", MessageMetadata(type, 0, "content", "friend", type.toLong()).isAutomaticAnalysisTarget())
        }
        for (type in listOf(42, 43, 48, 49, 50, 62, 10000, 10002)) {
            assertFalse("type=$type", MessageMetadata(type, 0, "content", "friend", type.toLong()).isAutomaticAnalysisTarget())
        }
        assertFalse(MessageMetadata(47, 0, "", "friend", 47).isAutomaticAnalysisTarget())
    }
}
