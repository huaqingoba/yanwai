package dev.jev.wechatmood.reply

import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryTurn
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** 同会话复用：命中只追加新消息，任何不确定都必须退回与无缓存时一致的完整请求。 */
class ReplyConversationCacheTest {
    private val settings = ReplySettings.fromInput("https://example.com/v1", "key", "m", variants = 1)
    private val relationship = ReplyRelationship.FRIEND

    private fun context(vararg texts: String, talker: String = "wxid_a") = ReplyContext(talker,
        texts.mapIndexed { index, text ->
            ReplyMessage(100L + index, if (index % 2 == 0) "对方" else "我",
                1_700_000_000_000L + index * 60_000L, text)
        })

    private fun assistant(replies: List<String>) = JSONObject().put("replies", replies).toString()

    private fun recorded(cache: ReplyConversationCache, first: ReplyContext): Pair<ReplyConversationCache.Key, JSONObject> {
        val payload = ReplyProtocol.payload(settings, first, "", "", "", relationship = relationship)
        val key = cache.keyFor(settings, first, relationship, "")
        cache.recordInitial(key, payload, first, assistant(listOf("嗯好")))
        return key to payload
    }

    @Test fun `added messages reuse the stored prefix and append one follow up turn`() {
        val cache = ReplyConversationCache()
        val first = context("在吗", "在")
        val (key, payload) = recorded(cache, first)
        val continuation = requireNotNull(cache.tryContinuation(key, settings, context("在吗", "在", "周末有空吗"),
            "想约", "自然一点", ""))
        val messages = continuation.payload.getJSONArray("messages")
        assertEquals(4, messages.length())
        assertEquals(payload.getJSONArray("messages").getJSONObject(0).getString("content"),
            messages.getJSONObject(0).getString("content"))
        assertEquals(payload.getJSONArray("messages").getJSONObject(1).getString("content"),
            messages.getJSONObject(1).getString("content"))
        assertEquals(assistant(listOf("嗯好")), messages.getJSONObject(2).getString("content"))
        val followUp = JSONObject(messages.getJSONObject(3).getString("content"))
        assertEquals("continue", followUp.getString("action"))
        assertEquals(1, followUp.getJSONArray("new_messages").length())
        assertEquals("周末有空吗", followUp.getJSONArray("new_messages").getJSONObject(0).getString("text"))
        assertEquals("想约", followUp.getString("draft"))
        assertEquals("自然一点", followUp.getString("direction"))
        assertFalse(continuation.payload.has("max_tokens"))
    }

    @Test fun `a change in either knowledge group starts a fresh prefix and identical knowledge is sent once`() {
        val cache = ReplyConversationCache()
        val chat = context("周末有空吗")
        val key = cache.keyFor(settings, chat, relationship, "")
        val persona = "狗头军师全文".repeat(500)
        val firstKnowledge = "$persona\n\n关系组全文"
        val first = ReplyProtocol.payload(settings, chat, "", "", firstKnowledge, relationship = relationship)
        cache.recordInitial(key, first, chat, assistant(listOf("有空")))
        for (changed in listOf("$persona\n\n选中的关系段落", "选中的人设段落\n\n关系组全文"))
            assertNull(cache.tryContinuation(key, settings, chat, "", "", changed))

        val same = requireNotNull(cache.tryContinuation(key, settings, chat, "", "", firstKnowledge))
        val messages = same.payload.getJSONArray("messages")
        assertTrue(messages.getJSONObject(0).getString("content").endsWith(firstKnowledge))
        assertFalse(JSONObject(messages.getJSONObject(3).getString("content")).has("reference_knowledge"))
    }

    @Test fun `regenerating without new messages asks for a fresh answer`() {
        val cache = ReplyConversationCache()
        val first = context("在吗", "在")
        val (key, _) = recorded(cache, first)
        val continuation = requireNotNull(cache.tryContinuation(key, settings, first, "", "", "",
            previous = "上次给的候选"))
        val followUp = JSONObject(continuation.payload.getJSONArray("messages").getJSONObject(3).getString("content"))
        assertEquals("regenerate", followUp.getString("action"))
        assertFalse(followUp.has("new_messages"))
        assertEquals("上次给的候选", followUp.getString("previous_suggestion"))
        assertEquals(4, cache.tryContinuation(key, settings, first, "", "", "")!!.payload.getJSONArray("messages").length())
    }

    @Test fun `disabled cache expired sessions history jumps and turn limits all fall back`() {
        val cache = ReplyConversationCache()
        val first = context("在吗", "在")
        val (key, _) = recorded(cache, first)
        assertNotNull(cache.tryContinuation(key, settings, context("在吗", "在", "新的"), "", "", ""))
        cache.enabled = false
        assertNull(cache.tryContinuation(key, settings, context("在吗", "在", "新的"), "", "", ""))
        cache.enabled = true

        // 过期
        assertNull(cache.tryContinuation(key, settings, context("在吗", "在", "新的"), "", "", "",
            nowMs = System.currentTimeMillis() + ReplyConversationCache.SESSION_TTL_MS + 1))
        // 历史跳跃：完全不重叠（另一段对话的消息 id 段）
        val elsewhere = ReplyContext("wxid_a", listOf(ReplyMessage(200L, "对方", 1_700_000_000_000L, "不在同一段"),
            ReplyMessage(201L, "我", 1_700_000_060_000L, "新的")))
        assertNull(cache.tryContinuation(key, settings, elsewhere, "", "", ""))
        // 历史跳跃：新增消息 id 比已发送的最后一条更旧
        val jumped = ReplyContext("wxid_a", listOf(ReplyMessage(100L, "对方", 1_700_000_000_000L, "在吗"),
            ReplyMessage(99L, "我", 1_699_999_000_000L, "旧消息")))
        assertNull(cache.tryContinuation(key, settings, jumped, "", "", ""))
        // 会话 id 不可用时不复用
        val anonymous = ReplyContext("wxid_a", listOf(ReplyMessage(0L, "对方", 0L, "在吗"),
            ReplyMessage(0L, "我", 0L, "在")))
        assertNull(cache.tryContinuation(key, settings, anonymous, "", "", ""))

        // 轮次上限
        val turns = ReplyConversationCache()
        var current = first
        val (turnKey, _) = recorded(turns, current)
        repeat(ReplyConversationCache.MAX_TURNS - 1) { index ->
            current = context("在吗", "在", "新消息$index")
            val next = requireNotNull(turns.tryContinuation(turnKey, settings, current, "", "", ""))
            turns.recordContinuation(turnKey, next, assistant(listOf("好")))
        }
        assertNull(turns.tryContinuation(turnKey, settings, context("在吗", "在", "又一条"), "", "", ""))
    }

    @Test fun `keys separate chats roles models backgrounds limits and variant counts`() {
        val cache = ReplyConversationCache()
        val base = context("在吗")
        val key = cache.keyFor(settings, base, relationship, "")
        val louder = ReplySettings.fromInput("https://example.com/v1", "key", "m", variants = 3)
        assertNotEquals(key, cache.keyFor(louder, base, relationship, ""))
        assertNotEquals(key, cache.keyFor(ReplySettings.fromInput("https://example.com/v1", "rotated-key", "m"),
            base, relationship, ""))
        assertNotEquals(key, cache.keyFor(settings.withConfigurationScope("memory"), base, relationship, ""))
        assertNotEquals(key, cache.keyFor(settings, base, ReplyRelationship.OTHER, "同事"))
        assertNotEquals(key, cache.keyFor(settings, base.copy(talker = "wxid_b"), relationship, ""))
        assertNotEquals(key, cache.keyFor(settings, base.copy(requestedMessages = 30), relationship, ""))
        assertNotEquals(key, cache.keyFor(settings, base.copy(background = ContactBackground("新背景", "v2")), relationship, ""))
        assertEquals(key, cache.keyFor(settings, base, relationship, ""))
        assertEquals("同事", cache.keyFor(settings, base, ReplyRelationship.OTHER, "  同事 ").customRelationship)
        cache.invalidateConversation("wxid_a")
        assertNull(cache.tryContinuation(key, settings, context("在吗", "在", "新"), "", "", ""))
    }

    @Test fun `focus id and both sides separate cache sessions and travel with continuation`() {
        val cache = ReplyConversationCache()
        val range = ReplyFocusRange(1, 1)
        val focused = context("旧上文", "选中目标", "后续回应").copy(
            requestedMessages = range.requestedMessages,
            focusWindow = ReplyFocusWindow(101, range))
        val key = cache.keyFor(settings, focused, relationship, "")
        val changedFocus = focused.copy(focusWindow = ReplyFocusWindow(100, range))
        val changedRange = focused.copy(focusWindow = ReplyFocusWindow(101, ReplyFocusRange(0, 2)))
        assertNotEquals(key, cache.keyFor(settings, changedFocus, relationship, ""))
        assertNotEquals(key, cache.keyFor(settings, changedRange, relationship, ""))
        assertNotEquals(key, cache.keyFor(settings, context("旧上文", "选中目标", "后续回应"), relationship, ""))

        val payload = ReplyProtocol.payload(settings, focused, "", "", "", focusMessageId = 101,
            relationship = relationship)
        cache.recordInitial(key, payload, focused, assistant(listOf("接住这句")))
        val continuation = requireNotNull(cache.tryContinuation(key, settings, focused, "", "",
            focusMessageId = 101))
        val user = JSONObject(continuation.userContent)
        assertTrue(user.getBoolean("focus_mode"))
        assertEquals(101L, user.getLong("focus_message_id"))
        assertEquals(1, user.getInt("focus_before_count"))
        assertEquals(1, user.getInt("focus_after_count"))
        assertNull(cache.tryContinuation(key, settings,
            focused.copy(messages = focused.messages.mapIndexed { index, message ->
                if (index == 1) message.copy(text = "已编辑的目标") else message
            }), "", "", focusMessageId = 101))
    }

    @Test fun `continuation coach budget shares the five variant output rule`() {
        val cache = ReplyConversationCache()
        val selected = settings.withVariants(5)
        val first = context("在吗")
        val key = cache.keyFor(selected, first, relationship, "")
        val payload = ReplyProtocol.payload(selected, first, "", "", "", relationship = relationship, includeCoach = true)
        cache.recordInitial(key, payload, first, assistant(listOf("嗯好")))

        val continuation = requireNotNull(cache.tryContinuation(key, selected, context("在吗", "周末有空吗？"),
            "", "", "", includeCoach = true))
        assertEquals(8000, continuation.payload.getInt("max_tokens"))
        assertEquals(ReplyProtocol.outputTokens(5, includeCoach = true), continuation.payload.getInt("max_tokens"))
    }

    @Test fun `edited archive and account scope use separate continuation prefixes`() {
        val cache = ReplyConversationCache()
        val chat = context("在吗", "在")
        val original = MemoryFact("称呼", "称呼我老大", "叫我老大", "对方", 1, chat.messages.last().time)
        val edited = original.copy(text = "称呼我英杰", quote = "叫我英杰")
        val firstTurn = MemoryTurn(listOf(original), emptyList())
        val editedTurn = MemoryTurn(listOf(edited), emptyList())
        val firstKey = cache.keyFor(settings, chat, relationship, "", firstTurn.fingerprint(), "account-a")
        val firstPayload = ReplyProtocol.payload(settings, chat, "", "", "", relationship = relationship, memory = firstTurn)
        cache.recordInitial(firstKey, firstPayload, chat, assistant(listOf("嗯好")))

        val updatedKey = cache.keyFor(settings, chat, relationship, "", editedTurn.fingerprint(), "account-a")
        assertNotEquals(firstKey, updatedKey)
        assertNull(cache.tryContinuation(updatedKey, settings, context("在吗", "在", "新消息"), "", "", ""))
        val otherAccount = cache.keyFor(settings, chat, relationship, "", firstTurn.fingerprint(), "account-b")
        assertNotEquals(firstKey, otherAccount)
        assertNull(cache.tryContinuation(otherAccount, settings, context("在吗", "在", "新消息"), "", "", ""))
        assertNotNull(cache.tryContinuation(firstKey, settings, context("在吗", "在", "新消息"), "", "", ""))
    }

    @Test fun `changed profile causes a full request containing the edited fact`() = runBlocking {
        MockWebServer().use { server ->
            fun envelope(reply: String) = JSONObject().put("choices", org.json.JSONArray().put(
                JSONObject().put("finish_reason", "stop").put("message",
                    JSONObject().put("content", JSONObject().put("replies", org.json.JSONArray().put(reply))
                        .put("reason", "理由").toString())))).toString()
            server.enqueue(MockResponse().setBody(envelope("嗯好")))
            server.enqueue(MockResponse().setBody(envelope("叫我英杰")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "secret", "m", variants = 1)
            val client = ReplyHttpClient(sessionCache = ReplyConversationCache())
            val chat = context("在吗", "在")
            val original = MemoryFact("称呼", "称呼我老大", "叫我老大", "对方", 1, chat.messages.last().time)
            val edited = original.copy(text = "称呼我英杰", quote = "叫我英杰")
            client.generate(config, chat, "", "", "", relationship = relationship,
                memory = MemoryTurn(listOf(original), emptyList()), accountScope = "account-a")
            val first = JSONObject(server.takeRequest().body.readUtf8())
            client.generate(config, context("在吗", "在", "新消息"), "", "", "", relationship = relationship,
                memory = MemoryTurn(listOf(edited), emptyList()), accountScope = "account-a")
            val second = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(2, first.getJSONArray("messages").length())
            assertEquals(2, second.getJSONArray("messages").length())
            val input = JSONObject(second.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertEquals("称呼我英杰", input.getJSONArray("contact_memory").getJSONObject(0).getString("text"))
            assertTrue(second.getJSONArray("messages").getJSONObject(0).getString("content").contains(MemoryTurn.GUIDANCE))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun `client reuses the prefix over http and a failed continuation only fails that attempt`() = runBlocking {
        MockWebServer().use { server ->
            fun envelope(reply: String) = JSONObject().put("choices", org.json.JSONArray().put(
                JSONObject().put("finish_reason", "stop").put("message",
                    JSONObject().put("content", JSONObject().put("replies", org.json.JSONArray().put(reply))
                        .put("reason", "理由").toString())))).toString()
            server.enqueue(MockResponse().setBody(envelope("嗯好")))
            server.enqueue(MockResponse().setBody(envelope("周六下午可以")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "secret", "m", variants = 1)
            val cache = ReplyConversationCache()
            val client = ReplyHttpClient(sessionCache = cache)
            val first = context("周末想去哪？")
            assertEquals("嗯好", client.generate(config, first, "", "", "").text)
            val firstBody = JSONObject(server.takeRequest().body.readUtf8())
            val second = context("周末想去哪？", "还没想好")
            assertEquals("周六下午可以", client.generate(config, second, "", "", "").text)
            val secondBody = JSONObject(server.takeRequest().body.readUtf8())
            val firstMessages = firstBody.getJSONArray("messages")
            val secondMessages = secondBody.getJSONArray("messages")
            assertEquals(firstMessages.length() + 2, secondMessages.length())
            assertEquals(firstMessages.getJSONObject(0).toString(), secondMessages.getJSONObject(0).toString())
            assertEquals(firstMessages.getJSONObject(1).toString(), secondMessages.getJSONObject(1).toString())
            assertTrue(secondMessages.getJSONObject(2).getString("content").contains("replies"))
            assertEquals("continue", JSONObject(secondMessages.getJSONObject(3).getString("content")).getString("action"))

            // 续写被拒：本次报错并作废前缀，下一次仍然是一次干净的完整请求。
            val third = context("周末想去哪？", "还没想好", "那去哪")
            server.enqueue(MockResponse().setResponseCode(401).setBody("denied"))
            val failure = runCatching { client.generate(config, third, "", "", "") }.exceptionOrNull()
            assertNotNull(failure)
            // 被拒的那次是续写请求：前缀加上追问，共 6 条。
            assertEquals(6, JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages").length())
            server.enqueue(MockResponse().setBody(envelope("都可以")))
            assertEquals("都可以", client.generate(config, third, "", "", "").text)
            val fourthBody = JSONObject(server.takeRequest().body.readUtf8())
            // 完整请求永远只有 system + user 两条，与没有缓存时完全一致。
            assertEquals(2, fourthBody.getJSONArray("messages").length())
            assertEquals(4, server.requestCount)
        }
    }
}
