package dev.jev.wechatmood.reply

import dev.jev.wechatmood.core.MoodLog
import org.json.JSONArray
import org.json.JSONObject

/**
 * 2.7.7 版轻量同会话复用。
 *
 * 只做一件事：把上一次成功请求的 messages（system + user + assistant）原样留在内存里，
 * 下一次同一会话、同一角色、同一模型、同一背景，且历史只是「在末尾多了几条新消息」时，
 * 复用这段前缀，只在末尾追加一条追问消息。服务端因此能命中 KV 前缀缓存。
 *
 * 任何不确定的情况都返回 null，调用方退回原来的完整请求，行为与没有这个缓存时完全一致：
 * 无会话、超时、超轮次、跨历史跳跃、消息 id 不可用、超出增量上限。
 * 关掉：构造时传 enabled = false，或把 [shared] 的 enabled 置 false，或给 client 传 null。
 */
class ReplyConversationCache(
    private val maxSessions: Int = MAX_SESSIONS,
    private val maxTurns: Int = MAX_TURNS,
    private val ttlMs: Long = SESSION_TTL_MS,
    @Volatile var enabled: Boolean = true,
) {
    /** 会话身份包含已确认账号、联系人，以及实际注入的档案与口吻指纹。 */
    internal data class Key(
        val endpoint: String,
        val model: String,
        val connectionFingerprint: String,
        val talker: String,
        val relationship: ReplyRelationship,
        val customRelationship: String,
        val backgroundRevision: String,
        val requestedMessages: Int,
        val focusMessageId: Long?,
        val focusBeforeCount: Int?,
        val focusAfterCount: Int?,
        val variants: Int,
        /** 口吻说明变了就不能复用旧前缀，否则续写请求会沿用不带口吻的系统提示词。 */
        val styleHash: String,
        val accountScope: String,
        val memoryFingerprint: String,
    )

    internal data class MessageEntry(val role: String, val content: String)

    private data class Session(
        val messages: List<MessageEntry>,
        val sentIds: Set<Long>,
        val lastMessageId: Long,
        val contextFingerprint: String,
        val turns: Int,
        val updatedAtMs: Long,
    )

    internal data class Continuation(
        val payload: JSONObject,
        val baseMessages: List<MessageEntry>,
        val userContent: String,
        val newMessageIds: Set<Long>,
        val latestMessageId: Long,
        val contextFingerprint: String,
    )

    private val lock = Any()
    private val sessions = LinkedHashMap<Key, Session>(maxSessions + 1, 0.75f, true)

    internal fun keyFor(settings: ReplySettings, context: ReplyContext,
        relationship: ReplyRelationship, customRelationship: String,
        memoryFingerprint: String = "", accountScope: String = "",
        focusMessageId: Long? = context.focusWindow?.focusMessageId): Key = Key(
        endpoint = settings.endpoint,
        model = settings.model,
        connectionFingerprint = settings.connectionFingerprint,
        talker = context.talker,
        relationship = relationship,
        customRelationship = relationship.customValue(customRelationship),
        backgroundRevision = context.background.revision,
        requestedMessages = context.requestedMessages,
        focusMessageId = focusMessageId,
        focusBeforeCount = context.focusWindow?.beforeCount,
        focusAfterCount = context.focusWindow?.afterCount,
        variants = settings.variants,
        styleHash = dev.jev.wechatmood.core.AnalysisCacheKey.digest(context.personalStyle.take(2000)),
        accountScope = accountScope,
        memoryFingerprint = memoryFingerprint,
    )

    /** 命中返回可发送的续写请求；否则 null，调用方走原来的一次性完整请求。 */
    internal fun tryContinuation(key: Key, settings: ReplySettings, context: ReplyContext, draft: String,
        direction: String, knowledge: String = "", previous: String = "", focusMessageId: Long? = null,
        nowMs: Long = System.currentTimeMillis(), includeCoach: Boolean = false): Continuation? {
        if (!enabled) return null
        val session = synchronized(lock) {
            sessions[key]?.takeIf { nowMs - it.updatedAtMs <= ttlMs && it.turns < maxTurns }
        } ?: return null
        if (key.focusMessageId != context.focusWindow?.focusMessageId ||
            key.focusBeforeCount != context.focusWindow?.beforeCount ||
            key.focusAfterCount != context.focusWindow?.afterCount) return null
        if (key.focusMessageId != null && session.contextFingerprint != context.fingerprint) return null
        // A mode change or newly relevant passages can change either group in the system message.
        val system = ReplyProtocol.systemPrompt(knowledge, settings.variants, key.relationship, context.personalStyle,
            includeMemory = key.memoryFingerprint.isNotEmpty(), includeCoach = includeCoach,
            focusMode = key.focusMessageId != null)
        if (session.messages.first().content != system) return null
        val newMessages = incrementalMessages(session, context.messages) ?: return null
        val userContent = ReplyProtocol.followUpUserContent(newMessages, draft, direction, previous, focusMessageId,
            context.focusWindow)
        val messages = JSONArray()
        for (entry in session.messages) {
            messages.put(JSONObject().put("role", entry.role).put("content", entry.content))
        }
        messages.put(JSONObject().put("role", "user").put("content", userContent))
        val request = JSONObject().put("model", settings.model).put("stream", false)
        // 与完整请求保持同一输出预算规则：单条候选沿用历史默认，不额外加 max_tokens。
        if (includeCoach || settings.variants > 1)
            request.put("max_tokens", ReplyProtocol.outputTokens(settings.variants, includeCoach))
        val payload = dev.jev.wechatmood.analysis.AnalysisThinking.apply(settings, request.put("messages", messages))
        MoodLog.i("REPLY_CACHE_HIT turn=${session.turns} added=${newMessages.size}")
        return Continuation(
            payload = payload,
            baseMessages = session.messages,
            userContent = userContent,
            newMessageIds = newMessages.mapNotNull { message -> message.id.takeIf { it > 0 } }.toSet(),
            latestMessageId = maxOf(session.lastMessageId, newMessages.maxOfOrNull { it.id } ?: 0L),
            contextFingerprint = context.fingerprint,
        )
    }

    /** 记录一次成功的完整请求，作为下次复用的前缀。 */
    internal fun recordInitial(key: Key, sentPayload: JSONObject, context: ReplyContext, assistantContent: String,
        nowMs: Long = System.currentTimeMillis()) {
        if (!enabled || assistantContent.isBlank() || assistantContent.length > MAX_ASSISTANT_CHARS) return
        val array = sentPayload.optJSONArray("messages") ?: return
        if (array.length() < 2) return
        val system = array.optJSONObject(0)?.optString("content")?.takeIf { it.isNotBlank() } ?: return
        val user = array.optJSONObject(1)?.opt("content") as? String ?: return
        if (user.isBlank()) return
        val ids = context.messages.mapNotNull { message -> message.id.takeIf { it > 0 } }.toSet()
        if (ids.isEmpty() || ids.size != context.messages.size) return
        if (system.length + user.length + assistantContent.length > MAX_SESSION_CHARS) return
        synchronized(lock) {
            sessions[key] = Session(
                messages = listOf(
                    MessageEntry("system", system),
                    MessageEntry("user", user),
                    MessageEntry("assistant", assistantContent),
                ),
                sentIds = ids,
                lastMessageId = context.messages.maxOfOrNull { it.id } ?: 0L,
                contextFingerprint = context.fingerprint,
                turns = 1,
                updatedAtMs = nowMs,
            )
            trim()
        }
    }

    /** 续写成功后把这一轮也接到前缀后面。 */
    internal fun recordContinuation(key: Key, continuation: Continuation, assistantContent: String,
        nowMs: Long = System.currentTimeMillis()) {
        if (!enabled || assistantContent.isBlank() || assistantContent.length > MAX_ASSISTANT_CHARS) return
        synchronized(lock) {
            val previous = sessions[key] ?: return
            if (previous.messages !== continuation.baseMessages) return
            val messages = continuation.baseMessages +
                MessageEntry("user", continuation.userContent) +
                MessageEntry("assistant", assistantContent)
            if (messages.sumOf { it.content.length } > MAX_SESSION_CHARS) {
                sessions.remove(key)
                return
            }
            sessions[key] = Session(
                messages = messages,
                sentIds = previous.sentIds + continuation.newMessageIds,
                lastMessageId = maxOf(previous.lastMessageId, continuation.latestMessageId),
                contextFingerprint = continuation.contextFingerprint,
                turns = previous.turns + 1,
                updatedAtMs = nowMs,
            )
            trim()
        }
    }

    internal fun invalidate(key: Key) { synchronized(lock) { sessions.remove(key) } }

    fun invalidateConversation(talker: String) = synchronized(lock) {
        sessions.keys.removeAll { it.talker == talker }
    }

    fun clear() = synchronized(lock) { sessions.clear() }

    /** 只允许严格向前、有重叠、数量有界的增量；其它一律当作缓存失效。 */
    private fun incrementalMessages(session: Session, current: List<ReplyMessage>): List<ReplyMessage>? {
        if (current.isEmpty() || session.sentIds.isEmpty()) return null
        if (current.any { it.id <= 0L }) return null
        val currentIds = current.map { it.id }
        if (currentIds.none { it in session.sentIds }) return null
        val added = current.filter { it.id !in session.sentIds }
        if (added.any { it.id <= session.lastMessageId }) return null
        if (added.size > MAX_INCREMENTAL_MESSAGES) return null
        return added
    }

    private fun trim() {
        while (sessions.size > maxSessions) {
            val oldest = sessions.keys.firstOrNull() ?: break
            sessions.remove(oldest)
        }
    }

    companion object {
        const val MAX_SESSIONS = 4
        const val MAX_TURNS = 6
        const val MAX_INCREMENTAL_MESSAGES = 12
        const val MAX_ASSISTANT_CHARS = 20_000
        const val MAX_SESSION_CHARS = 120_000
        const val SESSION_TTL_MS = 15 * 60_000L

        /** 微信进程内的共享实例：面板每次生成都会新建 client，前缀只能放在进程级。 */
        val shared = ReplyConversationCache()
    }
}
