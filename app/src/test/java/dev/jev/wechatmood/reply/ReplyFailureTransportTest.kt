package dev.jev.wechatmood.reply

import dev.jev.wechatmood.usage.TokenUsage
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 传输层验收：状态码 → 失败类型、finish_reason=length → TRUNCATED、响应体 usage → 记账。
 * 全程 MockWebServer，不访问外网、不带真实 Key。
 */
class ReplyFailureTransportTest {
    private fun settings(server: MockWebServer) = ReplySettings.fromInput(
        server.url("/${UUID.randomUUID()}/v1").toString(), "fake-key", "deepseek-chat")

    private fun payload() = JSONObject().put("model", "deepseek-chat").put("stream", false)
        .put("messages", org.json.JSONArray().put(JSONObject().put("role", "user").put("content", "sample")))

    private suspend fun failure(block: suspend () -> Unit): ReplyRequestFailure? = try {
        block()
        fail("必须抛出 ReplyRequestFailure")
        null
    } catch (e: ReplyRequestFailure) {
        e
    }

    @Test fun `401 and 403 surface as AUTH instead of a generic network error`() = runBlocking {
        for (code in listOf(401, 403)) MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":{"message":"bad key"}}"""))
            val failure = failure { ReplyHttpClient().request(settings(server), payload()) { it } }
            assertEquals(ReplyFailureKind.AUTH, failure?.kind)
            assertEquals(code, failure?.httpStatus ?: -1)
            assertTrue(failure!!.message!!.contains("API Key"))
        }
    }

    @Test fun `429 surfaces as RATE_LIMIT and 402 as QUOTA`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"slow down"}}"""))
            server.enqueue(MockResponse().setResponseCode(402).setBody("""{"error":{"code":"insufficient_quota"}}"""))
            assertEquals(ReplyFailureKind.RATE_LIMIT,
                failure { ReplyHttpClient().request(settings(server), payload()) { it } }?.kind)
            assertEquals(ReplyFailureKind.QUOTA,
                failure { ReplyHttpClient().request(settings(server), payload()) { it } }?.kind)
        }
    }

    @Test fun `truncated output is reported as TRUNCATED and never retried`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(
                """{"choices":[{"finish_reason":"length","message":{"content":"half"}}],
                   "usage":{"prompt_tokens":10,"completion_tokens":20}}"""))
            val failure = failure { ReplyHttpClient().request(settings(server), payload()) { it } }
            assertEquals(ReplyFailureKind.TRUNCATED, failure?.kind)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `unparsable output is MODEL_OUTPUT and an IO failure is NETWORK`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(
                """{"choices":[{"finish_reason":"stop","message":{"content":"not json"}}]}"""))
            val parseFailure = failure { ReplyHttpClient().request(settings(server), payload()) { body ->
                ReplyProtocol.parse(body, 1)
            } }
            assertEquals(ReplyFailureKind.MODEL_OUTPUT, parseFailure?.kind)
        }
        val cfg = ReplySettings.fromInput("http://127.0.0.1:1/v1", "fake-key", "deepseek-chat")
        val network = failure { ReplyHttpClient().request(cfg, payload()) { it } }
        assertEquals(ReplyFailureKind.NETWORK, network?.kind)
    }

    @Test fun `usage in the response body is recorded once per call`() = runBlocking {
        val recorded = CopyOnWriteArrayList<TokenUsage>()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(
                """{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}],
                   "usage":{"prompt_tokens":1200,"completion_tokens":300,"total_tokens":1500,
                            "prompt_cache_hit_tokens":800}}"""))
            val body = ReplyHttpClient(recordUsage = { _, usage -> recorded += usage })
                .request(settings(server), payload()) { it }
            assertTrue(body.contains("choices"))
        }
        assertEquals(1, recorded.size)
        assertEquals(1200L, recorded[0].input ?: -1L)
        assertEquals(300L, recorded[0].output ?: -1L)
        assertEquals(800L, recorded[0].cached ?: -1L)
        assertEquals(1500L, recorded[0].total ?: -1L)
    }

    @Test fun `response without usage still records the call with empty counters`() = runBlocking {
        val recorded = CopyOnWriteArrayList<TokenUsage>()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody(
                """{"choices":[{"finish_reason":"stop","message":{"content":"ok"}}]}"""))
            ReplyHttpClient(recordUsage = { _, usage -> recorded += usage }).request(settings(server), payload()) { it }
        }
        assertEquals(1, recorded.size)
        assertNull(recorded[0].input)
        assertNull(recorded[0].output)
        assertNull(recorded[0].total)
    }

    @Test fun `error envelope usage is recorded and the body never reaches the UI message`() = runBlocking {
        val recorded = CopyOnWriteArrayList<TokenUsage>()
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(429).setBody(
                """{"usage":{"prompt_tokens":9,"completion_tokens":1},
                   "error":{"message":"rate limited for sk-secret"}}"""))
            val failure = failure {
                ReplyHttpClient(recordUsage = { _, usage -> recorded += usage })
                    .request(settings(server), payload()) { it }
            }
            assertEquals(ReplyFailureKind.RATE_LIMIT, failure?.kind)
            assertTrue(!failure!!.message!!.contains("sk-secret"))
        }
        assertEquals(1, recorded.size)
        assertEquals(9L, recorded[0].input ?: -1L)
    }
}
