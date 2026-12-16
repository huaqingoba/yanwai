package dev.jev.wechatmood.group

import dev.jev.wechatmood.hook.MessageMetadata
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class GroupRolesTest {
    private val talker = "friends@chatroom"

    private fun row(id: Long, time: Long, speaker: String, text: String, serverId: Long = 0, type: Int = 1) =
        MessageMetadata(type, 0, "$speaker:\n$text", talker, id, time, serverId = serverId)

    @Test fun countsStartsRepliesRelaysAndHoursWithoutKeepingMessageText() {
        val quote = "<msg><appmsg><title>周末聚餐</title><type>57</type><refermsg><type>1</type>" +
            "<content>今晚去哪儿吃饭？</content><displayname>陈</displayname><svrid>104</svrid></refermsg></appmsg></msg>"
        val share = "<msg><appmsg><title>文件</title><type>5</type></appmsg></msg>"
        val rows = listOf(
            row(6, 4_000_000, "林", "项目上线", type = 1),
            row(5, 3_900_000, "周", quote, serverId = 105, type = 49),
            row(4, 3_800_000, "陈", share, serverId = 104, type = 49),
            row(3, 700_000, "林", "周末去聚餐"),
            row(2, 600_000, "周", "我可以"),
            row(1, 500_000, "戴", "好"),
        )
        val stats = GroupRoleAccumulator(talker, ZoneId.of("UTC"), includeTopics = true).also { acc ->
            rows.forEach(acc::addDescending)
        }.finish()
        val members = stats.members.associateBy { it.speaker }

        assertEquals(6, stats.messages)
        assertEquals(1, members.getValue("群成员 · 陈").starts)
        assertEquals(1, members.getValue("群成员 · 陈").relays)
        assertEquals(1, members.getValue("群成员 · 周").quotedReplies)
        assertEquals(2, members.getValue("群成员 · 林").adjacentReplies)
        assertEquals(1, members.getValue("群成员 · 周").adjacentReplies)
        assertEquals(0, members.getValue("群成员 · 戴").adjacentReplies)
        assertEquals(0, stats.unresolvedQuotes)
        assertEquals(1, stats.links.single { it.from == "群成员 · 周" && it.to == "群成员 · 陈" }.quoted)
        assertEquals(2, stats.links.single { it.from == "群成员 · 林" && it.to == "群成员 · 周" }.adjacent)
        assertEquals(1, members.getValue("群成员 · 林").topics.getValue("工作协作"))
        assertEquals(1, members.getValue("群成员 · 林").topics.getValue("约饭出行"))
        assertTrue(members.values.all { it.hourly.size == 24 })
        assertFalse(stats.toString().contains("今晚去哪儿吃饭"))
    }

    @Test fun ambiguousServerIdsAndUnknownSpeakersStayUnattributed() {
        val quote = "<msg><appmsg><title>原消息</title><type>57</type><refermsg><type>1</type>" +
            "<content>原文</content><svrid>9</svrid></refermsg></appmsg></msg>"
        val rows = listOf(MessageMetadata(1, 0, "没有发言人标记", talker, 4, 400),
            row(3, 300, "甲", quote, type = 49), row(2, 200, "乙", "一", serverId = 9),
            row(1, 100, "丙", "二", serverId = 9))
        val stats = GroupRoleAccumulator(talker).also { acc -> rows.forEach(acc::addDescending) }.finish()

        assertEquals(4, stats.messages)
        assertEquals(1, stats.unknownMessages)
        assertEquals(1, stats.unresolvedQuotes)
        assertTrue(stats.members.none { it.speaker == "群成员 · 未知" })
    }

    @Test fun groupDetectionAndStreamingOrderAreExplicit() {
        assertTrue(GroupRoleAccumulator.isGroup(talker))
        assertFalse(GroupRoleAccumulator.isGroup("alice"))
        assertFalse(GroupRoleAccumulator.isGroup("@chatroom"))
        val accumulator = GroupRoleAccumulator(talker)
        accumulator.addDescending(row(2, 200, "甲", "后"))
        assertThrows(IllegalArgumentException::class.java) { accumulator.addDescending(row(1, 300, "乙", "前")) }
    }
}
