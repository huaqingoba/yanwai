package dev.jev.wechatmood.reply

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyProtocolTest {
    private val settings = ReplySettings.fromInput("https://example.com", "key", "test-model", variants = 1)
    private val context = ReplyContext("a", listOf(ReplyMessage(1, "对方", 1700000000000, "周末想去哪？")))

    @Test fun `protocol includes evidence draft and user direction separately from instructions`() {
        val payload = ReplyProtocol.payload(settings, context, "想看电影", "自然一点", "资料")
        assertEquals("test-model", payload.getString("model"))
        assertFalse(payload.getBoolean("stream"))
        val messages = payload.getJSONArray("messages")
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        val input = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals("想看电影", input.getString("draft"))
        assertEquals("自然一点", input.getString("direction"))
        assertEquals("对方", input.getJSONArray("messages").getJSONObject(0).getString("speaker"))
        assertTrue(input.getJSONArray("messages").getJSONObject(0).getString("time").contains("2023"))
    }

    @Test fun `valid structured reply parses but incomplete or refusal results fail closed`() {
        assertEquals("去看电影吧？", ReplyProtocol.parse(envelope("{\"reply\":\"去看电影吧？\",\"reason\":\"回应邀约\"}")).text)
        assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse(envelope("", "stop")) }
        assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse(envelope("半句话", "length")) }
        assertThrows(IllegalStateException::class.java) { ReplyProtocol.parse("{\"choices\":[]}") }
    }

    @Test fun `model sees whether evidence was expanded or limited to loaded page`() {
        for (source in ReplyContextSource.entries) {
            val payload = ReplyProtocol.payload(settings, context.copy(source = source), "", "", "")
            val evidence = JSONObject(payload.getJSONArray("messages").getJSONObject(1).getString("content"))
            assertEquals(source.name, evidence.getString("context_source"))
            assertEquals(source == ReplyContextSource.LOADED_PAGE, evidence.getBoolean("page_only"))
            assertFalse(evidence.getBoolean("media_included"))
        }
    }

    @Test fun `focus request marks the selected row and explains the centered context`() {
        val focused = ReplyContext("a", listOf(
            ReplyMessage(9, "对方", 1700000000000, "很早的上文"),
            ReplyMessage(10, "我", 1700000060000, "选中的旧消息"),
            ReplyMessage(11, "对方", 1700000120000, "之后的回应")),
            source = ReplyContextSource.LOCAL_HISTORY, requestedMessages = 3,
            focusWindow = ReplyFocusWindow(10, ReplyFocusRange(1, 1)))
        val payload = ReplyProtocol.payload(settings, focused, "", "", "", focusMessageId = 10)
        val messages = payload.getJSONArray("messages")
        assertTrue(messages.getJSONObject(0).getString("content").contains(
            "focus_message_id 是用户长按选中的重点消息"))
        val evidence = JSONObject(messages.getJSONObject(1).getString("content"))
        assertEquals(10L, evidence.getLong("focus_message_id"))
        assertTrue(evidence.getBoolean("focus_mode"))
        assertEquals(1, evidence.getInt("focus_before_count"))
        assertEquals(1, evidence.getInt("focus_after_count"))
        val rows = evidence.getJSONArray("messages")
        assertFalse(rows.getJSONObject(0).has("is_focus"))
        assertTrue(rows.getJSONObject(1).getBoolean("is_focus"))
        assertEquals(10L, rows.getJSONObject(1).getLong("id"))
        assertEquals(1, rows.getJSONObject(2).getLong("id") - rows.getJSONObject(1).getLong("id"))

        val followUp = JSONObject(ReplyProtocol.followUpUserContent(emptyList(), "", "",
            focusMessageId = 10, focusWindow = focused.focusWindow))
        assertEquals(10L, followUp.getLong("focus_message_id"))
        assertTrue(followUp.getBoolean("focus_mode"))
        assertEquals(1, followUp.getInt("focus_before_count"))
        assertEquals(1, followUp.getInt("focus_after_count"))
    }

    @Test fun `focused evidence refuses to omit its selected message`() {
        val window = ReplyFocusWindow(99, ReplyFocusRange(1, 1))
        val context = ReplyContext("a", listOf(ReplyMessage(1, "对方", 1, "only other message")),
            focusWindow = window, requestedMessages = 3)
        assertThrows(IllegalArgumentException::class.java) {
            ReplyProtocol.payload(settings, context, "", "", "", focusMessageId = 99)
        }
    }

    @Test fun `Moments request is a single comment with every attached image`() {
        val images = (1..3).map { ReplyImage(9, "对方", 1700000000000, "data:image/jpeg;base64,$it") }
        val moments = ReplyContext("wxid_author", listOf(ReplyMessage(9, "对方", 1700000000000, "朋友圈正文")),
            targetImage = images.first(), targetImages = images, momentsMode = true)
        val payload = ReplyProtocol.payload(settings, moments, "", "", "")
        val system = payload.getJSONArray("messages").getJSONObject(0).getString("content")
        assertTrue(system.contains("朋友圈评论"))
        assertTrue(system.contains("附图共 3 张"))
        val parts = payload.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals(4, parts.length())
        assertEquals("image_url", parts.getJSONObject(3).getString("type"))
    }

    @Test fun `unsupported Moments image model retries once with text and marks the fallback`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"error":{"code":"image_input_not_supported","message":"image input not supported"}}"""))
            server.enqueue(MockResponse().setBody(envelope("""{"replies":["拍得真好看"],"reason":"回应风景照"}""")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "key", "m", variants = 1)
            val image = ReplyImage(9, "对方", 1700000000000, "data:image/jpeg;base64,AA==")
            val moments = ReplyContext("wxid_author", listOf(ReplyMessage(9, "对方", 1700000000000, "朋友圈正文")),
                targetImage = image, targetImages = listOf(image), momentsMode = true, momentsImageCount = 1)
            val result = ReplyHttpClient(sessionCache = null).generate(config, moments, "", "", "")
            assertTrue(result.imageFallback)
            assertTrue(result.reason.contains("模型不支持图片"))
            assertEquals(2, server.requestCount)
            server.takeRequest() // the rejected multimodal request
            val fallback = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(fallback.getJSONArray("messages").getJSONObject(0).getString("content")
                .contains("不得猜测缺失图片"))
            assertTrue(fallback.getJSONArray("messages").getJSONObject(1).getString("content").contains("朋友圈正文"))
        }
    }

    @Test fun `short messages stay ordered and are not alternatives or one merged reply`() {
        val result = ReplyProtocol.parse(envelope("""{"replies":[" 好呀 ","周六下午怎么样？"],"reason":"先回应再确认时间"}"""))
        assertEquals(listOf("好呀", "周六下午怎么样？"), result.parts)
        assertEquals("好呀\n周六下午怎么样？", result.text)
        assertEquals(listOf("好的"), ReplyProtocol.parse(envelope("""{"reply":"好的"}""")).parts)
    }

    @Test fun `structured coach explanations align with each generated reply`() {
        val body = envelope("""{"replies":["好呀，周六可以。","这周不太行，下周呢？"],"reason":"回应邀约","coaching":[{"scene":"INVITE","goal":"确认日期","anchor":"对方问周末安排","risk":"具体时间还未知","alternative":"周六下午你有空吗？","practice":"换成双方方便的时间。"},{"scene":"DECLINE","goal":"礼貌拒绝并给出替代","anchor":"对方提出这周见面","risk":"不要承诺没有确认的时间","alternative":"这周有安排了，下周再约可以吗？","practice":"练习补上清楚的边界。"}]}""")
        val result = ReplyProtocol.parse(body)
        assertEquals(2, result.coaching.size)
        assertEquals(ReplyScene.INVITE, result.coaching[0]?.scene)
        assertTrue(result.coaching[1]!!.display().contains("礼貌拒绝"))
        val partial = ReplyProtocol.parse(envelope("""{"replies":["好呀","周六见"],"coaching":[{"scene":"INVITE"}]}"""))
        assertTrue(partial.coaching.isEmpty())
    }

    @Test fun `coach is included in the same request and does not create an extra call`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("""{"replies":["周六一起看电影吗？"],"reason":"回应周末邀约","coaching":[{"scene":"INVITE","goal":"发出明确邀请","anchor":"对方提到周末","risk":"不要默认对方有空","alternative":"你周末有空的话，要不要一起看电影？","practice":"把活动换成你真心想提议的安排。"}]}""")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "key", "m", variants = 1)
            val result = ReplyHttpClient(sessionCache = null).generate(config, context, "想看电影", "自然一点", "资料")
            assertEquals(ReplyScene.INVITE, result.coaching.single()!!.scene)
            val request = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(1, server.requestCount)
            assertEquals(1900, request.getInt("max_tokens"))
            assertTrue(request.getJSONArray("messages").getJSONObject(0).getString("content")
                .contains(ReplyCoaching.GUIDANCE))
        }
    }

    @Test fun `malformed segments never fall back to a misleading partial reply`() {
        listOf("[]", "[\"\"]", "[\"好的\",null]", "[\"好的\",3]", "[{}]", "\"好的\"",
            org.json.JSONArray(List(7) { "好" }).toString(),
            org.json.JSONArray(listOf("字".repeat(4000), "字".repeat(4001))).toString()
        ).forEach { parts ->
            assertThrows(IllegalStateException::class.java) {
                ReplyProtocol.parse(envelope("""{"replies":$parts,"reply":"不要静默退回这条"}"""))
            }
        }
    }

    @Test fun `http carries selected relationship and returns individual messages`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("""{"replies":["嗯好","你也早点休息"],"reason":"关心家人"}""")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "secret", "m", variants = 1)
            val result = ReplyHttpClient().generate(config, context, "", "别太正式", "家庭资料",
                relationship = ReplyRelationship.YOUNGER_SIBLING)
            assertEquals(listOf("嗯好", "你也早点休息"), result.parts)
            val messages = JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("messages")
            val input = JSONObject(messages.getJSONObject(1).getString("content"))
            assertEquals("younger_sibling", input.getJSONObject("relationship").getString("id"))
            assertEquals("弟弟妹妹", input.getJSONObject("relationship").getString("label"))
            assertTrue(messages.getJSONObject(0).getString("content").contains(ReplyRelationship.YOUNGER_SIBLING.guidance))
        }
    }

    @Test fun `http detects business errors and never returns raw sensitive service body`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope("{\"reply\":\"好的\",\"reason\":\"确认\"}")))
            val config = ReplySettings.fromInput(server.url("/v1").toString(), "secret", "m", variants = 1)
            val client = ReplyHttpClient()
            assertEquals("好的", client.generate(config, context, "", "", "").text)
            val request = server.takeRequest()
            assertEquals("/v1/chat/completions", request.path)
            assertEquals("Bearer secret", request.getHeader("Authorization"))
            server.enqueue(MockResponse().setResponseCode(401).setBody("secret 用户聊天"))
            val failure = runCatching { client.generate(config, context, "", "", "") }.exceptionOrNull()!!
            assertFalse(failure.message.orEmpty().contains("secret"))
            assertFalse(failure.message.orEmpty().contains("用户聊天"))
        }
    }

    private fun envelope(content: String, finish: String = "stop") = JSONObject().put("choices", org.json.JSONArray().put(
        JSONObject().put("finish_reason", finish).put("message", JSONObject().put("content", content)))).toString()
}
