package dev.jev.wechatmood.reply

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyCompletionTest {
    private fun context(vararg texts: String) = ReplyContext("wxid_a", texts.mapIndexed { index, text ->
        ReplyMessage(100L + index, if (index % 2 == 0) "对方" else "我", 1_700_000_000_000L + index, text)
    })

    private fun settings(server: MockWebServer, variants: Int) =
        ReplySettings.fromInput(server.url("/v1").toString(), "key", "m", variants = variants)

    private fun envelope(replies: List<String>, reason: String = "理由", finish: String = "stop"): String =
        JSONObject().put("choices", JSONArray().put(JSONObject().put("finish_reason", finish)
            .put("message", JSONObject().put("content", JSONObject()
                .put("replies", JSONArray(replies)).put("reason", reason).toString())))).toString()

    @Test fun `short first response gets one completion request and merged results stop at requested count`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(listOf("甲", "乙", "丙"))))
            // The model over-produces by one; the supplement parser accepts only the two requested additions.
            server.enqueue(MockResponse().setBody(envelope(listOf("丁", "戊", "多余候选"))))
            var usageCalls = 0
            val result = ReplyHttpClient(sessionCache = null, recordUsage = { _, _ -> usageCalls++ })
                .generate(settings(server, 5), context("周末有空吗？"), "想约", "自然一点", "资料")

            assertEquals(listOf("甲", "乙", "丙", "丁", "戊"), result.parts)
            assertEquals(2, server.requestCount)
            assertEquals(2, usageCalls)
            val first = JSONObject(server.takeRequest().body.readUtf8())
            val supplement = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(8000, first.getInt("max_tokens"))
            assertEquals(first.getInt("max_tokens"), supplement.getInt("max_tokens"))
            val firstMessages = first.getJSONArray("messages")
            val supplementMessages = supplement.getJSONArray("messages")
            assertEquals(firstMessages.getJSONObject(0).toString(), supplementMessages.getJSONObject(0).toString())
            assertEquals(4, supplementMessages.length())
            val instruction = supplementMessages.getJSONObject(3).getString("content")
            assertTrue(instruction.contains("只返回了 3 条不同候选"))
            assertTrue(instruction.contains("还差 2 条"))
            assertTrue(instruction.contains("甲"))
            assertTrue(instruction.contains("不要重复"))
        }
    }

    @Test fun `supplement candidates are trimmed and deduplicated and a single duplicate does not trigger a loop`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(listOf(" 甲 ", "甲", "乙"))))
            server.enqueue(MockResponse().setBody(envelope(listOf("乙", "丙"))))
            val result = ReplyHttpClient(sessionCache = null)
                .generate(settings(server, 3), context("想去哪里？"), "", "", "")

            assertEquals(listOf("甲", "乙"), result.parts)
            assertTrue(result.reason.contains("本次模型只返回 2/3 条候选"))
            assertEquals(2, server.requestCount)
            server.takeRequest()
            val supplement = JSONObject(server.takeRequest().body.readUtf8())
            assertTrue(supplement.getJSONArray("messages").getJSONObject(3).getString("content")
                .contains("只返回了 2 条不同候选，还差 1 条"))
        }
    }

    @Test fun `failed supplement keeps valid initial candidates and reports the short count`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(listOf("先给一条"), reason = "原因".repeat(1000))))
            server.enqueue(MockResponse().setResponseCode(429).setBody("rate limited"))
            val result = ReplyHttpClient(sessionCache = null)
                .generate(settings(server, 4), context("有空吗？"), "", "", "")

            assertEquals(listOf("先给一条"), result.parts)
            assertTrue(result.reason.contains("本次模型只返回 1/4 条候选"))
            assertTrue(result.reason.length <= 2000)
            assertEquals(2, server.requestCount)
            server.takeRequest()
            server.takeRequest()
            Unit
        }
    }

    @Test fun `primary HTTP and parsing failures never cause a completion request`() = runBlocking {
        MockWebServer().use { server ->
            val client = ReplyHttpClient(sessionCache = null)
            val config = settings(server, 3)
            var expectedRequests = 0
            for (code in listOf(401, 429)) {
                server.enqueue(MockResponse().setResponseCode(code).setBody("rejected"))
                assertNotNull(runCatching { client.generate(config, context("你好"), "", "", "") }.exceptionOrNull())
                assertEquals(++expectedRequests, server.requestCount)
                server.takeRequest()
            }
            server.enqueue(MockResponse().setBody(envelope(listOf("解析失败"), finish = "length")))
            assertNotNull(runCatching { client.generate(config, context("你好"), "", "", "") }.exceptionOrNull())
            assertEquals(++expectedRequests, server.requestCount)
            server.takeRequest()
            Unit
        }
    }

    @Test fun `image text fallback also completes a short response once`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400)
                .setBody("""{"error":{"code":"image_input_not_supported","message":"image input not supported"}}"""))
            server.enqueue(MockResponse().setBody(envelope(listOf("甲", "乙"))))
            server.enqueue(MockResponse().setBody(envelope(listOf("丙"))))
            val image = ReplyImage(1, "对方", 1_700_000_000_000L, "data:image/jpeg;base64,AA==")
            val moments = context("朋友圈正文").copy(targetImage = image, targetImages = listOf(image),
                momentsMode = true, momentsImageCount = 1)
            val result = ReplyHttpClient(sessionCache = null).generate(settings(server, 3), moments, "", "", "")

            assertTrue(result.imageFallback)
            assertEquals(listOf("甲", "乙", "丙"), result.parts)
            assertEquals(3, server.requestCount)
            server.takeRequest()
            server.takeRequest()
            val supplement = JSONObject(server.takeRequest().body.readUtf8())
            assertFalse(supplement.toString().contains("data:image"))
            assertEquals(ReplyProtocol.outputTokens(3, includeCoach = true), supplement.getInt("max_tokens"))
        }
    }

    @Test fun `cached continuation also runs one completion against the same system prompt`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(envelope(listOf("一", "二", "三"))))
            server.enqueue(MockResponse().setBody(envelope(listOf("四"))))
            server.enqueue(MockResponse().setBody(envelope(listOf("五", "六"))))
            val config = settings(server, 3)
            val client = ReplyHttpClient(sessionCache = ReplyConversationCache())
            assertEquals(listOf("一", "二", "三"), client.generate(config, context("在吗"), "", "", "").parts)
            val initial = JSONObject(server.takeRequest().body.readUtf8())

            val completed = client.generate(config, context("在吗", "周末有空吗？"), "想约", "自然一点", "")
            assertEquals(listOf("四", "五", "六"), completed.parts)
            assertEquals(3, server.requestCount)
            val continuation = JSONObject(server.takeRequest().body.readUtf8())
            val supplement = JSONObject(server.takeRequest().body.readUtf8())
            assertEquals(4, continuation.getJSONArray("messages").length())
            assertEquals(6, supplement.getJSONArray("messages").length())
            assertEquals(initial.getJSONArray("messages").getJSONObject(0).toString(),
                supplement.getJSONArray("messages").getJSONObject(0).toString())
            assertEquals(ReplyProtocol.outputTokens(3, includeCoach = true), supplement.getInt("max_tokens"))
        }
    }
}
