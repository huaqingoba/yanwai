package dev.jev.wechatmood.agent

import dev.jev.wechatmood.mcp.McpToolRegistry
import dev.jev.wechatmood.reply.ReplySettings
import org.json.JSONArray
import org.json.JSONObject

internal interface AgentHistoryStore {
    suspend fun load(): String?
    suspend fun save(value: String): Boolean
}

data class AgentMessage(val role: String, val content: String)

internal object AgentHistoryCodec {
    const val MAX_MESSAGES = 40
    const val MAX_CONTENT_CHARS = 8_000
    const val MAX_TOTAL_CHARS = 48_000

    fun encode(messages: List<JSONObject>): String {
        val values = JSONArray()
        var total = 0
        messages.asSequence().filter { it.optString("role") in setOf("user", "assistant") }
            .mapNotNull { message ->
                val content = message.optString("content").take(MAX_CONTENT_CHARS)
                content.takeIf(String::isNotBlank)?.let { AgentMessage(message.optString("role"), it) }
            }.toList().takeLast(MAX_MESSAGES).forEach { message ->
                if (total + message.content.length > MAX_TOTAL_CHARS) return@forEach
                total += message.content.length
                values.put(JSONObject().put("role", message.role).put("content", message.content))
            }
        return values.toString()
    }

    fun decode(raw: String?): List<JSONObject> = runCatching {
        val values = JSONArray(raw ?: "[]")
        val messages = (0 until values.length()).mapNotNull { index ->
            val item = values.optJSONObject(index) ?: return@mapNotNull null
            val role = item.optString("role")
            val content = item.optString("content").take(MAX_CONTENT_CHARS)
            if (role !in setOf("user", "assistant") || content.isBlank()) null
            else JSONObject().put("role", role).put("content", content)
        }.takeLast(MAX_MESSAGES)
        var total = 0
        messages.filter { message ->
            val content = message.optString("content")
            if (total + content.length > MAX_TOTAL_CHARS) false else {
                total += content.length
                true
            }
        }
    }.getOrDefault(emptyList())
}

internal class AgentSession(
    private val settings: () -> ReplySettings,
    private val builtins: AgentTools,
    private val mcp: McpToolRegistry?,
    private val store: AgentHistoryStore,
    private val loop: AgentLoop = AgentLoop(),
) {
    private val messages = mutableListOf<JSONObject>()
    val history: List<AgentMessage>
        get() = messages.map { AgentMessage(it.optString("role"), it.optString("content")) }

    suspend fun restore() {
        messages.clear()
        messages += AgentHistoryCodec.decode(store.load())
    }

    suspend fun send(
        input: String,
        confirmSend: suspend (AgentConfirmation) -> Boolean,
        onEvent: (AgentEvent) -> Unit,
    ): AgentLoopResult {
        val text = input.trim().take(4_000)
        if (text.isBlank()) return AgentLoopResult.Failed("请输入问题")
        messages += JSONObject().put("role", "user").put("content", text)
        val working = mutableListOf(JSONObject().put("role", "system").put("content", SYSTEM_INSTRUCTIONS))
        working += messages
        val result = try {
            loop.run(working, settings(), builtins, mcp, confirmSend, onEvent)
        } finally {
            messages.clear()
            messages += AgentHistoryCodec.decode(AgentHistoryCodec.encode(working))
            runCatching { store.save(AgentHistoryCodec.encode(messages)) }
        }
        return result
    }

    companion object {
        private const val SYSTEM_INSTRUCTIONS = "你是言外的微信内助手。只能依据工具返回的数据回答；不得编造本机数据。" +
            "本机内置查询工具只读。wechat_send_text 只能在用户看到并点击确认卡片后执行，不得绕过确认或在后台发送。"
    }
}
