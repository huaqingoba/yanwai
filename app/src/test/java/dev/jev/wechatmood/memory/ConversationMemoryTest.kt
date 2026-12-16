package dev.jev.wechatmood.memory

import dev.jev.wechatmood.analysis.JevProtocol
import dev.jev.wechatmood.analysis.LlmEmotionProtocol
import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.reply.ReplyContactKey
import dev.jev.wechatmood.reply.ReplyContext
import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplyMessage
import dev.jev.wechatmood.reply.ReplyProtocol
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationMemoryTest {
    private val msg = MemoryMessage(12, 1000, "对方", "我现在住在杭州")
    private val fact = MemoryFact("居住地", "现居杭州", "现在住在杭州", "对方", msg.id, msg.time)
    private fun operation(source: MemoryMessage = msg, text: String = "现居杭州", op: String = "keep") =
        JSONObject().put("topic", "居住地").put("subject", "contact").put("text", text).put("id", source.id).put("quote", source.text).put("op", op)
    private fun response(vararg ops: JSONObject): String {
        val result = JSONObject().put("replies", JSONArray(listOf(listOf("好呀"))))
            .put("memory_changes", JSONArray(ops.toList()))
        return JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("content", result.toString())))).toString()
    }

    @Test fun normalReplyUsesStoredMemoryWithoutRequestingOrApplyingUpdates() = runBlocking {
        val config = ReplySettings.fromInput("https://example.org/v1", "test", "chat")
        val turn = MemoryTurn(listOf(fact), emptyList(), ownStyle = "短句")
        val payload = turn.decorate(ReplyProtocol.payload(config,
            ReplyContext("friend", listOf(ReplyMessage(msg.id, msg.speaker, msg.time, msg.text))), "未发草稿", "", ""))
        val sent = payload.getJSONArray("messages")
        val evidence = JSONObject(sent.getJSONObject(1).getString("content"))
        assertFalse(evidence.has("memory_source_ids"))
        assertFalse(sent.getJSONObject(0).getString("content").contains("memory_changes"))
        assertEquals("短句", evidence.getJSONObject("conversation_style").getString("my_style"))
        assertFalse(evidence.getJSONObject("conversation_style").has("their_style"))
        assertTrue(turn.changes.isEmpty())
        val later = msg.copy(id = 13, time = 2000, text = "周末好无聊，不知道干嘛")
        val next = MemoryTurn(MemoryTurn.relevant(listOf(fact), listOf(later)), emptyList())
        val decorated = next.decorate(LlmEmotionProtocol.payload(AnalysisInput(later.text, "friend"), config))
        val state = JSONObject(decorated.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals("现居杭州", state.getJSONArray("contact_memory").getJSONObject(0).getString("text"))
        assertFalse(state.getJSONArray("contact_memory").getJSONObject(0).getBoolean("important"))
    }

    @Test fun importantIsExposedAsDataWithoutChangingTheOrderingOfFacts() {
        val important = fact.copy(important = true)
        val normal = fact.copy(topic = "昵称", messageId = 9)
        val turn = MemoryTurn(listOf(important, normal), emptyList())
        val context = JSONObject(turn.contextPrefixJson().toString()).getJSONArray("contact_memory")

        assertEquals("居住地", context.getJSONObject(0).getString("topic"))
        assertTrue(context.getJSONObject(0).getBoolean("important"))
        assertEquals("昵称", context.getJSONObject(1).getString("topic"))
        assertFalse(context.getJSONObject(1).getBoolean("important"))
    }

    @Test fun relevantPrioritizesMatchedFactsAndStillIncludesImportantRecentProfile() {
        val breakup = MemoryFact("感情状态", "刚和对象分手，目前单身", "我们分手了", "对方", 20, 2000)
        val food = MemoryFact("饮食偏好", "对花生过敏", "我对花生过敏", "对方", 10, 1000)
        val unrelated = MemoryTurn.relevant(listOf(food, breakup), listOf(msg.copy(id = 30, time = 3000, text = "周末好无聊")))
        assertEquals(listOf("感情状态", "饮食偏好"), unrelated.map { it.topic })

        val dinner = MemoryTurn.relevant(listOf(food, breakup), listOf(msg.copy(id = 31, time = 3000, text = "晚上吃什么菜")))
        assertEquals(listOf("饮食偏好", "感情状态"), dinner.map { it.topic })
    }

    @Test fun contactFactRejectsOwnMessagesSmallTalkAndSensitiveInfo() {
        for (source in listOf(
            msg.copy(speaker = "我", text = "我不吃辣"),
            msg.copy(text = "哈哈哈"),
            msg.copy(text = "我的手机号是 13812345678"),
            msg.copy(text = "密码是 abc123"),
        )) {
            val turn = MemoryTurn(emptyList(), listOf(source))
            turn.capture(response(operation(source, "测试记录")))
            assertTrue(source.text, turn.changes.isEmpty())
        }
    }

    @Test fun agreementRequiresProposalAndLaterAcceptanceFromDifferentPeople() {
        val proposal = msg.copy(text = "周六三点在书店见？", speaker = "我")
        val confirmation = msg.copy(id = 13, time = 2000, text = "好，三点书店见")
        val op = operation(confirmation, "双方约好周六三点在书店见").put("subject", "shared").put("topic", "约定·书店")
        val turn = MemoryTurn(emptyList(), listOf(proposal, confirmation))
        turn.capture(response(op))
        assertTrue(turn.changes.isEmpty())
        op.put("proposal_id", proposal.id).put("proposal_quote", proposal.text)
        turn.capture(response(op))
        assertEquals(1, turn.changes.size)
        assertEquals("双方约好周六三点在书店见", turn.changes.single().fact.text)
        val stored = MemoryBook().apply { apply(turn.changes, turn.checked) }
        assertEquals(proposal, MemoryBook.read(stored.json()).facts.values.single().proposal)
        val sameSpeaker = MemoryTurn(emptyList(), listOf(proposal.copy(speaker = "对方"), confirmation))
        sameSpeaker.capture(response(op))
        assertTrue(sameSpeaker.changes.isEmpty())
    }

    @Test fun repeatedFactAddsSupportWithoutReplacingOriginalEvidence() {
        val later = msg.copy(id = 14, time = 3000)
        val turn = MemoryTurn(listOf(fact), listOf(later))
        turn.capture(response(operation(later)))
        val book = MemoryBook(mutableMapOf(fact.key to fact))
        book.apply(turn.changes, turn.checked)
        val reinforced = requireNotNull(book.facts[fact.key])
        assertEquals(later.time, reinforced.time)
        assertEquals(fact.messageId, reinforced.messageId)
        assertEquals(fact.quote, reinforced.quote)
        assertEquals(setOf(fact.messageId, later.id), reinforced.supportIds)
        assertEquals(FactReviewOrigin.RULE, reinforced.lastReview?.origin)
    }

    @Test fun sourceMustBeFromThisTurnAndCannotStealQuoteFromAnotherMessage() {
        val other = msg.copy(id = 13, text = "另一个人的原话")
        val turn = MemoryTurn(emptyList(), listOf(msg, other))
        turn.capture(response(operation().put("id", 22), operation().put("quote", other.text)))
        assertTrue(turn.changes.isEmpty())
        assertTrue(turn.checked.isEmpty())
        turn.capture(response())
        assertEquals(listOf(msg.id, other.id), turn.checked)
    }

    @Test fun newerEvidenceUpdatesAndExplicitRetractionSurvivesReplay() {
        val changed = msg.copy(id = 13, time = 2000, text = "我已经搬到成都了")
        val book = MemoryBook()
        fun apply(source: MemoryMessage, op: String, text: String) {
            val turn = MemoryTurn(book.facts.values.toList(), listOf(source))
            turn.capture(response(operation(source, text, op)))
            book.apply(turn.changes, turn.checked)
        }
        apply(changed, "keep", "现居成都")
        apply(msg, "keep", "现居杭州")
        assertEquals("现居成都", book.facts.values.single().text)
        apply(changed.copy(id = 14, time = 3000, text = "我不在成都住了"), "forget", "")
        assertEquals("现居成都", book.facts.values.single().text)
        assertEquals(FactFreshness.ARCHIVED, MemoryFreshness.info(book.facts.values.single(), 4_000).state)
        book.seen.clear()
        apply(changed, "keep", "现居成都")
        assertEquals("现居成都", book.facts.values.single().text)
    }

    @Test fun manualCorrectionAndForgettingWinOverInFlightModelResults() {
        val book = MemoryBook()
        book.facts[fact.key] = fact.copy(manual = true, text = "用户已纠正")
        book.apply(listOf(MemoryChange(fact.copy(time = 2000, messageId = 13), true)), emptyList())
        assertEquals("用户已纠正", book.facts[fact.key]?.text)
        book.forget(fact.key)
        val restored = MemoryBook.read(book.json())
        restored.apply(listOf(MemoryChange(fact.copy(topic = "现在住在哪儿"))), emptyList())
        assertTrue(restored.facts.isEmpty())
        assertFalse(book.json().contains(msg.text))
        assertFalse(book.json().contains("杭州"))
    }

    @Test fun nativeAnalysisReadsExistingFactsWithoutAddingClassificationQuestions() {
        val input = AnalysisInput("今天住哪儿？", "friend")
        val turn = MemoryTurn(listOf(fact), emptyList())
        val native = JevProtocol.payload(input, "model")
        turn.addContext(native.getJSONObject("state"))
        assertEquals(fact.text, native.getJSONObject("state").getJSONArray("contact_memory").getJSONObject(0).getString("text"))
        assertFalse(native.getJSONObject("questions").has("memory_change"))
    }

    @Test fun anOrdinaryAnalysisNeverRequestsExtractionEvenWithMessageEvidence() {
        val turn = MemoryTurn(listOf(fact), listOf(msg))
        val config = ReplySettings.fromInput("https://example.com", "test", "model")
        val payload = LlmEmotionProtocol.payload(AnalysisInput(msg.text, "friend", messageId = msg.id), config)
        assertFalse(turn.decorate(payload).toString().contains("memory_source_ids"))
        assertTrue(turn.checked.isEmpty())
    }

    @Test fun forgettingAlsoRejectsAConcurrentUpdateFromBeforeUserAction() {
        val book = MemoryBook()
        book.facts[fact.key] = fact
        book.forget(fact.key, now = 3000)
        book.apply(listOf(MemoryChange(fact.copy(time = 2000, messageId = 13))), emptyList())
        assertTrue(book.facts.isEmpty())
        book.apply(listOf(MemoryChange(fact.copy(time = 4000, messageId = 14))), emptyList())
        assertEquals(14L, book.facts.values.single().messageId)
    }

    @Test fun noFutureFactsAndNoCrossAccountOrGroupOwner() {
        assertTrue(MemoryTurn.relevant(listOf(fact), listOf(msg.copy(time = 999))).isEmpty())
        val a = "1".repeat(64)
        assertNotEquals(ReplyContactKey.of(a, "friend"), ReplyContactKey.of("2".repeat(64), "friend"))
        assertNull(ReplyContactKey.of(a, "group@chatroom"))
        assertNull(ReplyContactKey.of(null, "friend"))
    }

    @Test fun decorateInjectsOwnStyleAndRealSamplesIntoUserPrefixWithoutMutatingSystemPrompt() {
        val turn = MemoryTurn(
            known = listOf(fact),
            examined = emptyList(),
            ownStyle = "每条 5-12 字，句末不加句号，常用“确实”“行吧”",
            ownSamples = listOf("确实 这玩意挺离谱的", "行吧那晚点再说"),
        )
        val config = ReplySettings.fromInput("https://example.com", "test", "model")
        val payload = ReplyProtocol.payload(config, ReplyContext("friend", listOf(ReplyMessage(1, "对方", 1000, "吃了吗"))), "", "", "")
        val originalSystem = payload.getJSONArray("messages").getJSONObject(0).getString("content")
        turn.decorate(payload)
        val system = payload.getJSONArray("messages").getJSONObject(0).getString("content")
        val user = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertEquals(originalSystem, system)
        // 2.7.7 的回复系统提示词里没有 2.33 那句固定措辞，改为断言档案被塞进 user 前缀而不是系统提示词。
        assertTrue(user.has("conversation_style"))
        assertFalse(system.contains("确实 这玩意挺离谱的"))
        val style = user.getJSONObject("conversation_style")
        assertTrue(style.getString("my_style").contains("每条 5-12 字"))
        assertTrue(style.getJSONArray("my_samples").toString().contains("确实 这玩意挺离谱的"))
        assertTrue(MemoryTurn.isGoodStyleSample("确实 这玩意挺离谱的"))
        assertFalse(MemoryTurn.isGoodStyleSample("哈哈哈哈"))
        assertFalse(MemoryTurn.isGoodStyleSample("我的手机号是13812345678"))
    }

    @Test fun styleUpdateEditsAndDeletesOwnStyleAndClearsLegacyPeerStyle() {
        val row = JSONObject()
            .put("ownStyle", "旧的我的口吻")
            .put("peerStyle", "旧的对方口吻")
            .put("ownSamples", JSONArray(listOf("样本1", "样本2")))
        MemoryStorage.applyStyleUpdate(row, text = "  新的我的口吻  ")
        assertEquals("新的我的口吻", row.getString("ownStyle"))
        assertFalse(row.has("peerStyle"))
        assertEquals(2, row.getJSONArray("ownSamples").length())

        MemoryStorage.applyStyleUpdate(row, text = "   ")
        assertFalse(row.has("ownStyle"))
        assertFalse(row.has("ownSamples"))
        assertFalse(row.has("peerStyle"))
    }
}
