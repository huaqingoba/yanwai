package dev.jev.wechatmood.agent

import android.content.Context
import dev.jev.wechatmood.datatools.ContactCategory
import dev.jev.wechatmood.datatools.ContactRecord
import dev.jev.wechatmood.datatools.DataQuery
import dev.jev.wechatmood.datatools.ExportFormat
import dev.jev.wechatmood.datatools.GroupActivity
import dev.jev.wechatmood.datatools.GroupMember
import dev.jev.wechatmood.datatools.GroupRecord
import dev.jev.wechatmood.datatools.MessageHit
import dev.jev.wechatmood.datatools.MessageKind
import dev.jev.wechatmood.datatools.QueryPage
import dev.jev.wechatmood.datatools.WeChatDataExport
import dev.jev.wechatmood.datatools.WeChatDataRepository
import dev.jev.wechatmood.datatools.WeChatWriteActions
import org.json.JSONArray
import org.json.JSONObject

internal interface AgentDataSource {
    suspend fun contacts(category: ContactCategory, keyword: String, offset: Int, limit: Int): QueryPage<ContactRecord>
    suspend fun groups(keyword: String, offset: Int, limit: Int): QueryPage<GroupRecord>
    suspend fun members(chatroomId: String, offset: Int, limit: Int): QueryPage<GroupMember>
    suspend fun activity(days: Int, chatroomId: String?, offset: Int, limit: Int): QueryPage<GroupActivity>
    suspend fun messages(query: DataQuery): QueryPage<MessageHit>
}

internal class AgentTools(
    private val data: AgentDataSource,
    private val exportMessages: suspend (List<MessageHit>, ExportFormat, String, Long?, Long?) -> String,
    private val sendText: suspend (String, String) -> String,
) {
    val tools: List<AgentTool> = listOf(
        AgentTool(CONTACTS, "按类别或关键词搜索本机联系人。", schema(
            "category" to enumProperty(ContactCategory.entries.map { it.name }),
            "keyword" to stringProperty("昵称、备注或微信号关键词"),
            "offset" to integerProperty(), "limit" to integerProperty()),
            ::searchContacts),
        AgentTool(GROUPS, "搜索本机群聊列表。", schema(
            "keyword" to stringProperty("群名或群 ID 关键词"), "offset" to integerProperty(), "limit" to integerProperty()),
            ::listGroups),
        AgentTool(MEMBERS, "读取指定群聊的本机成员列表。", schema(
            "chatroom_id" to stringProperty("群聊 ID"), "offset" to integerProperty(), "limit" to integerProperty(),
            required = listOf("chatroom_id")), ::groupMembers),
        AgentTool(ACTIVE_GROUPS, "按本机消息统计群聊近期活跃度。", schema(
            "days" to integerProperty(), "chatroom_id" to stringProperty("可选群聊 ID"),
            "offset" to integerProperty(), "limit" to integerProperty()), ::activeGroups),
        AgentTool(MESSAGES, "按会话、关键词、类型和时间搜索本机消息。", messageSchema(), ::searchMessages),
        AgentTool(EXPORT, "将本机消息查询结果导出为 CSV、Markdown 或 TXT。", schema(
            "format" to enumProperty(listOf("csv", "md", "txt")),
            "talker" to stringProperty("可选会话 ID"), "keyword" to stringProperty("消息关键词"),
            "kind" to enumProperty(MessageKind.entries.map { it.name }),
            "start_time_sec" to integerProperty(), "end_time_sec" to integerProperty(),
            required = listOf("format")), ::export),
        AgentTool(SEND_TEXT, "请求发送一条微信文本；实际发送必须先通过界面确认卡片。", schema(
            "talker" to stringProperty("接收人微信 ID 或群聊 ID"), "text" to stringProperty("要发送的文本"),
            required = listOf("talker", "text")), { "发送请求必须由界面确认卡片授权。" }),
    )

    fun tool(name: String) = tools.firstOrNull { it.name == name }

    suspend fun executeConfirmedSend(argsJson: String): String {
        val args = parseArgs(argsJson) ?: return "发送参数无效"
        val talker = args.optString("talker").trim()
        val text = args.optString("text").trim()
        if (talker.isBlank() || text.isBlank()) return "接收人和消息内容不能为空"
        return sendText(talker, text).take(MAX_RESULT_CHARS)
    }

    private suspend fun searchContacts(raw: String): String {
        val args = parseArgs(raw) ?: return "联系人查询参数无效"
        val category = args.optString("category").let { picked ->
            ContactCategory.entries.firstOrNull { it.name.equals(picked, true) || it.label == picked } ?: ContactCategory.ALL
        }
        val page = data.contacts(category, args.optString("keyword"), offset(args), limit(args))
        return page(page, page.items.map { item -> JSONObject()
            .put("username", item.username).put("display_name", item.displayName)
            .put("alias", item.alias).put("nickname", item.nickname).put("remark", item.remark)
            .put("category", category.name) })
    }

    private suspend fun listGroups(raw: String): String {
        val args = parseArgs(raw) ?: return "群聊查询参数无效"
        val page = data.groups(args.optString("keyword"), offset(args), limit(args))
        return page(page, page.items.map { item -> JSONObject()
            .put("chatroom_id", item.chatroomId).put("display_name", item.displayName)
            .put("member_count", item.memberCount).put("owner", item.owner) })
    }

    private suspend fun groupMembers(raw: String): String {
        val args = parseArgs(raw) ?: return "群成员查询参数无效"
        val id = args.optString("chatroom_id").trim()
        if (id.isBlank()) return "群聊 ID 不能为空"
        val page = data.members(id, offset(args), limit(args))
        return page(page, page.items.map { item -> JSONObject()
            .put("username", item.username).put("display_name", item.displayName).put("is_owner", item.isOwner) })
    }

    private suspend fun activeGroups(raw: String): String {
        val args = parseArgs(raw) ?: return "活跃群聊查询参数无效"
        val page = data.activity(args.optInt("days", 7).coerceIn(1, 365),
            args.optString("chatroom_id").takeIf(String::isNotBlank), offset(args), limit(args))
        return page(page, page.items.map { item -> JSONObject()
            .put("chatroom_id", item.chatroomId).put("display_name", item.displayName)
            .put("message_count", item.messageCount).put("active_senders", item.activeSenders)
            .put("unknown_sender_messages", item.unknownSenderMessages)
            .put("first_time_sec", item.firstTimeSec).put("last_time_sec", item.lastTimeSec) })
    }

    private suspend fun searchMessages(raw: String): String {
        val args = parseArgs(raw) ?: return "消息查询参数无效"
        val query = dataQuery(args, offset(args), limit(args))
        val page = data.messages(query)
        return page(page, page.items.map(::messageJson))
    }

    private suspend fun export(raw: String): String {
        val args = parseArgs(raw) ?: return "导出参数无效"
        val format = when (args.optString("format").lowercase()) {
            "csv" -> ExportFormat.CSV
            "md", "markdown" -> ExportFormat.MARKDOWN
            "txt" -> ExportFormat.TXT
            else -> return "导出格式仅支持 CSV、MD、TXT"
        }
        val query = dataQuery(args, 0, 200)
        val result = data.messages(query)
        if (!result.available) return result.error ?: "消息查询失败"
        return exportMessages(result.items, format, query.talker.ifBlank { "聊天记录" }, query.startTimeSec, query.endTimeSec)
            .take(MAX_RESULT_CHARS)
    }

    private fun dataQuery(args: JSONObject, offset: Int, limit: Int): DataQuery {
        val kindName = args.optString("kind")
        val kind = MessageKind.entries.firstOrNull { it.name.equals(kindName, true) || it.label == kindName } ?: MessageKind.ALL
        return DataQuery(
            talker = args.optString("talker"), keyword = args.optString("keyword"), kind = kind,
            startTimeSec = args.longOrNull("start_time_sec"), endTimeSec = args.longOrNull("end_time_sec"),
            limit = limit, offset = offset)
    }

    private fun page(page: QueryPage<*>, items: List<JSONObject>) = JSONObject()
        .put("total", page.total).put("has_more", page.hasMore).put("items", JSONArray(items))
        .put("warnings", JSONArray(page.warnings)).put("error", page.error)
        .toString().take(MAX_RESULT_CHARS)

    private fun messageJson(item: MessageHit) = JSONObject()
        .put("message_id", item.msgId).put("talker", item.talker).put("sender", item.sender)
        .put("time_sec", item.createTimeSec).put("kind", item.kind.name)
        .put("text", item.text.take(2000)).put("quoted_text", item.quotedText?.take(1000))

    private fun offset(args: JSONObject) = args.optInt("offset", 0).coerceAtLeast(0)
    private fun limit(args: JSONObject) = args.optInt("limit", 50).coerceIn(1, 200)
    private fun parseArgs(raw: String) = runCatching { JSONObject(raw) }.getOrNull()

    companion object {
        const val CONTACTS = "wechat_search_contacts"
        const val GROUPS = "wechat_list_groups"
        const val MEMBERS = "wechat_group_members"
        const val ACTIVE_GROUPS = "wechat_active_groups"
        const val MESSAGES = "wechat_search_messages"
        const val EXPORT = "wechat_export"
        const val SEND_TEXT = "wechat_send_text"
        const val MAX_RESULT_CHARS = 8_000

        fun inWeChat(context: Context, account: String?): AgentTools {
            val repository = WeChatDataRepository.inWeChat(account)
            val source = object : AgentDataSource {
                override suspend fun contacts(category: ContactCategory, keyword: String, offset: Int, limit: Int) =
                    repository.contacts(category, keyword, offset, limit)
                override suspend fun groups(keyword: String, offset: Int, limit: Int) = repository.groups(keyword, offset, limit)
                override suspend fun members(chatroomId: String, offset: Int, limit: Int) = repository.members(chatroomId, offset, limit)
                override suspend fun activity(days: Int, chatroomId: String?, offset: Int, limit: Int) =
                    repository.activity(days = days, chatroomId = chatroomId, offset = offset, limit = limit)
                override suspend fun messages(query: DataQuery) = repository.messages(query)
            }
            val writes = WeChatWriteActions.inWeChat(account)
            return AgentTools(source, { rows, format, subject, start, end ->
                val result = WeChatDataExport.save(context, rows, format, subject, start, end)
                result.path?.let { "导出完成：$it（${result.rows} 条）" } ?: result.error.orEmpty()
            }, { talker, text ->
                val result = writes.sendText(talker, text)
                if (result.ok) "已发送" else "发送失败：${result.message}"
            })
        }

        private fun schema(vararg properties: Pair<String, JSONObject>, required: List<String> = emptyList()) = JSONObject()
            .put("type", "object").put("properties", JSONObject().apply { properties.forEach { put(it.first, it.second) } })
            .put("required", JSONArray(required))
        private fun stringProperty(description: String) = JSONObject().put("type", "string").put("description", description)
        private fun integerProperty() = JSONObject().put("type", "integer")
        private fun enumProperty(values: List<String>) = JSONObject().put("type", "string").put("enum", JSONArray(values))
        private fun messageSchema() = schema(
            "talker" to stringProperty("可选会话 ID"), "keyword" to stringProperty("消息关键词"),
            "kind" to enumProperty(MessageKind.entries.map { it.name }),
            "start_time_sec" to integerProperty(), "end_time_sec" to integerProperty(),
            "offset" to integerProperty(), "limit" to integerProperty())
        private fun JSONObject.longOrNull(key: String) = if (!has(key) || isNull(key)) null else optLong(key)
    }
}
