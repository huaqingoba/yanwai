package dev.jev.wechatmood.agent

import dev.jev.wechatmood.datatools.ContactCategory
import dev.jev.wechatmood.datatools.ContactRecord
import dev.jev.wechatmood.datatools.DataQuery
import dev.jev.wechatmood.datatools.ExportFormat
import dev.jev.wechatmood.datatools.GroupActivity
import dev.jev.wechatmood.datatools.GroupMember
import dev.jev.wechatmood.datatools.GroupRecord
import dev.jev.wechatmood.datatools.MessageHit
import dev.jev.wechatmood.datatools.QueryPage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AgentToolsTest {
    @Test fun schemasAndRoutesCoverReadToolsAndGuardSendDispatcher() = kotlinx.coroutines.runBlocking {
        val data = FakeData()
        val sends = AtomicInteger()
        var exportFormat: ExportFormat? = null
        val tools = AgentTools(data, { _, format, _, _, _ -> exportFormat = format; "Download/export.${format.extension}" },
            { _, _ -> sends.incrementAndGet(); "sent" })

        assertEquals(setOf("wechat_search_contacts", "wechat_list_groups", "wechat_group_members",
            "wechat_active_groups", "wechat_search_messages", "wechat_export", "wechat_send_text"),
            tools.tools.map { it.name }.toSet())
        assertTrue(tools.tools.all { it.jsonSchema.optString("type") == "object" })
        assertTrue(tools.tool(AgentTools.CONTACTS)!!.execute("{\"category\":\"MUTUAL\",\"keyword\":\"林\"}").contains("wxid_friend"))
        tools.tool(AgentTools.GROUPS)!!.execute("{}")
        tools.tool(AgentTools.MEMBERS)!!.execute("{\"chatroom_id\":\"room@chatroom\"}")
        tools.tool(AgentTools.ACTIVE_GROUPS)!!.execute("{\"days\":30}")
        tools.tool(AgentTools.MESSAGES)!!.execute("{\"talker\":\"room@chatroom\",\"kind\":\"TEXT\"}")
        assertEquals("room@chatroom", data.lastTalker)
        assertTrue(tools.tool(AgentTools.EXPORT)!!.execute("{\"format\":\"md\"}").contains("export.md"))
        assertEquals(ExportFormat.MARKDOWN, exportFormat)

        tools.tool(AgentTools.SEND_TEXT)!!.execute("{\"talker\":\"wxid_friend\",\"text\":\"hello\"}")
        assertEquals(0, sends.get())
        assertEquals("sent", tools.executeConfirmedSend("{\"talker\":\"wxid_friend\",\"text\":\"hello\"}"))
        assertEquals(1, sends.get())
        assertEquals(ContactCategory.MUTUAL, data.lastCategory)
    }

    @Test fun historyCodecStoresOnlyBoundedUserAndAssistantText() {
        val encoded = AgentHistoryCodec.encode(listOf(
            JSONObject().put("role", "system").put("content", "system secret"),
            JSONObject().put("role", "tool").put("content", "tool result"),
            JSONObject().put("role", "user").put("content", "question"),
            JSONObject().put("role", "assistant").put("content", "answer"),
        ))

        assertFalse(encoded.contains("system secret"))
        assertFalse(encoded.contains("tool result"))
        assertEquals(listOf("user", "assistant"), AgentHistoryCodec.decode(encoded).map { it.getString("role") })
        assertTrue(AgentHistoryCodec.encode((0..100).map {
            JSONObject().put("role", "user").put("content", "message-$it")
        }).length < AgentHistoryCodec.MAX_TOTAL_CHARS)
    }

    private class FakeData : AgentDataSource {
        var lastCategory = ContactCategory.ALL
        var lastTalker = ""
        override suspend fun contacts(category: ContactCategory, keyword: String, offset: Int, limit: Int): QueryPage<ContactRecord> {
            lastCategory = category
            return QueryPage(items = listOf(ContactRecord("wxid_friend", nickname = keyword)))
        }
        override suspend fun groups(keyword: String, offset: Int, limit: Int) = QueryPage<GroupRecord>()
        override suspend fun members(chatroomId: String, offset: Int, limit: Int) = QueryPage<GroupMember>()
        override suspend fun activity(days: Int, chatroomId: String?, offset: Int, limit: Int) = QueryPage<GroupActivity>()
        override suspend fun messages(query: DataQuery): QueryPage<MessageHit> {
            lastTalker = query.talker
            return QueryPage(items = emptyList())
        }
    }
}
