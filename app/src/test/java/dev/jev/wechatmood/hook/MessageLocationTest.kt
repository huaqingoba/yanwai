package dev.jev.wechatmood.hook

import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyFocusRange
import dev.jev.wechatmood.reply.ReplyFocusWindow
import dev.jev.wechatmood.reply.ReplyHistory
import dev.jev.wechatmood.reply.ReplyMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageLocationTest {
    @Test fun parsesLocationLabelsCoordinatesAndXmlEntities() {
        assertEquals("[位置] 北京市朝阳区某地（POI 名） 坐标 116.397,39.917", MessageLocation.parse(
            "<msg><location x=\"116.3974\" y=\"39.9172\" label=\"北京市朝阳区某地\" poiname=\"POI 名\" /></msg>"))
        assertEquals("[位置] Tom & Jerry", MessageLocation.parse(
            "<msg><location label=\"Tom &amp; Jerry\" /></msg>"))
    }

    @Test fun missingCoordinatesAreOmittedAndMalformedOrNonLocationXmlFailsClosed() {
        assertEquals("[位置] 只有地址", MessageLocation.parse("<msg><location label=\"只有地址\" x=\"116.3\" /></msg>"))
        assertNull(MessageLocation.parse(""))
        assertNull(MessageLocation.parse("<msg><location label=\"坏 XML\"></msg>"))
        assertNull(MessageLocation.parse("<msg><title>普通文本</title></msg>"))
        assertNull(MessageLocation.parse("<appmsg><location label=\"非位置消息\" /></appmsg>"))
    }

    @Test fun messageMetadataUsesTheGroupUnwrappedLocationAndHonorsTheGate() {
        val xml = "<msg><location x=\"116.3974\" y=\"39.9172\" label=\"北京\" poiname=\"公园\" /></msg>"
        val row = MessageMetadata(48, 0, "wxid_sender:\n$xml", "group@chatroom", 42)
        assertTrue(row.isAnalysisContent())
        assertEquals("[位置] 北京（公园） 坐标 116.397,39.917", row.plainText())
        assertEquals(row.plainText(), row.analysisText())
        assertTrue(row.isReplyTarget())
        assertFalse(row.isAnalysisContent(includeLocation = false))
        assertNull(row.plainText(includeLocation = false))
        assertNull(row.analysisText(includeLocation = false))
        assertFalse(row.isReplyTarget(includeLocation = false))
        assertEquals("[位置] 北京（公园） 坐标 116.397,39.917", row.copy(isSend = 1, content = xml).plainText())
    }

    @Test fun disabledLocationCountsAsMediaAndNeverEntersMessageAnalysisContext() {
        val location = MessageMetadata(48, 0, "<msg><location label=\"位置\" /></msg>", "friend", 2)
        val target = MessageMetadata(1, 0, "正文", "friend", 3)
        val enabled = MessageContext.collect(target, 1, includeLocation = true) { location }!!
        assertEquals("[位置] 位置", enabled.context.single().text)
        val disabled = MessageContext.collect(target, 1, includeLocation = false) { location }!!
        assertTrue(disabled.context.isEmpty())
        assertEquals(1, disabled.coverage.omittedMedia)
        assertNull(MessageContext.collect(location, 0, includeLocation = false) { null })
    }

    @Test fun describedCardsEnterReplyAndAnalysisContextsWithoutInflatingMediaCounts() {
        val nickname = "\u5c0f\u738b"
        val card = MessageMetadata(42, 0, "<msg nickname=\"$nickname\" />", "friend", 7, 700)
        assertEquals("[\u540d\u7247] $nickname", ReplyHistory.message(card)?.text)
        val history = ReplyContext.collect("friend", listOf(card))
        assertEquals("[\u540d\u7247] $nickname", history.messages.single().text)
        assertEquals(0, history.omittedMedia)

        val photo = MessageMetadata(3, 0, "private image path", "friend", 8, 800)
        val system = MessageMetadata(10000, 0, "system event", "friend", 9, 900)
        val target = MessageMetadata(1, 0, "later", "friend", 10, 1000)
        val input = MessageContext.collect(target, 3) { listOf(card, photo, system, target).getOrNull(it) }!!
        assertEquals(listOf("[\u540d\u7247] $nickname"), input.context.map { it.text })
        assertEquals(1, input.coverage.omittedMedia)
    }

    @Test fun replyHistoryAndContextIncludeLocationsOnlyWhenEnabled() {
        val location = MessageMetadata(48, 0, "<msg><location label=\"北海公园\" /></msg>", "friend", 42, 100)
        assertEquals("[位置] 北海公园", ReplyHistory.message(location)?.text)
        assertNull(ReplyHistory.message(location, includeLocation = false))

        val enabled = ReplyContext.collect("friend", listOf(location), includeLocation = true)
        assertEquals("[位置] 北海公园", enabled.messages.single().text)
        assertEquals(0, enabled.omittedMedia)

        val disabled = ReplyContext.collect("friend", listOf(location), includeLocation = false)
        assertTrue(disabled.messages.isEmpty())
        assertEquals(1, disabled.omittedMedia)

        val target = MessageMetadata(1, 0, "正文", "friend", 3, 300)
        val focusWindow = ReplyFocusWindow(3, ReplyFocusRange(1, 0))
        val live = ReplyContext("friend", listOf(ReplyMessage(3, "对方", 300, "正文")), focusWindow = focusWindow)
        val focusedEnabled = ReplyContext.collectFocused("friend", listOf(location), target, emptyList(),
            focusWindow, live, includeLocation = true)
        assertEquals("[位置] 北海公园", focusedEnabled.messages.first().text)
        assertEquals(0, focusedEnabled.omittedMedia)

        val focusedDisabled = ReplyContext.collectFocused("friend", listOf(location), target, emptyList(),
            focusWindow, live, includeLocation = false)
        assertFalse(focusedDisabled.messages.any { it.text.startsWith("[位置]") })
        assertEquals(1, focusedDisabled.omittedMedia)
    }

    @Test fun cachedReplyContextCanRemoveLocationRowsAndLocationOnlyPostEvidence() {
        val context = ReplyContext("friend", listOf(
            dev.jev.wechatmood.reply.ReplyMessage(1, "对方", 1, "前文"),
            dev.jev.wechatmood.reply.ReplyMessage(2, "对方", 2, "[位置] 北京"),
            dev.jev.wechatmood.reply.ReplyMessage(3, "对方", 3, "朋友圈\n正文：正文 [位置] 北京")),
            momentsPostText = "正文\n[位置] 北京")
        val filtered = context.withoutLocationEvidence()

        assertEquals(listOf("前文", "朋友圈\n正文：正文"), filtered.messages.map { it.text })
        assertEquals("正文", filtered.momentsPostText)
    }
}
