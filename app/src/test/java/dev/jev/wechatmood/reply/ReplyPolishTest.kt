package dev.jev.wechatmood.reply

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReplyPolishTest {
    @Test fun parsesNormalAndCodeFencedCandidateArrays() {
        val normal = parseCandidates("[\"你好，我会尽快回复。\",\"谢谢提醒，我周末前答复。\"]", "我会回复", 2)
        val fenced = parseCandidates("```json\n[\"第一条\",\"第二条\"]\n```", "原文", 2)

        assertEquals(listOf("你好，我会尽快回复。", "谢谢提醒，我周末前答复。"), normal.map { it.text })
        assertEquals(listOf("第一条", "第二条"), fenced.map { it.text })
    }

    @Test fun dropsDuplicatesLongQuotedPrefixedAndEmptyCandidatesAndStripsControls() {
        val control = JSONArray().put("保留\u0001控制符").put("重复").put("重复")
            .put("\"被引号包裹\"").put("以下是润色结果").put("x".repeat(60)).put("")
        val candidates = parseCandidates(control.toString(), "短", 5)

        assertEquals(listOf("保留 控制符", "重复"), candidates.map { it.text })
        assertTrue(candidates.none { candidate -> candidate.text.any(Char::isISOControl) })
    }

    @Test fun malformedJsonIsRejectedAndUnicodeLengthUsesCodePoints() {
        assertThrows(Exception::class.java) { parseCandidates("not json", "原文", 2) }
        assertEquals(2, estimateLength("A😀"))
        assertNull(validateCandidate("x".repeat(50), "短"))
        assertNull(validateCandidate("   ", "原文"))
    }

    @Test fun choosesHighestProbabilityAndKeepsOriginalOrderForTiesOrMissingValues() {
        val candidates = listOf(Candidate("一", 0.4f), Candidate("二", 0.8f), Candidate("三", 0.8f))
        assertEquals(1, chooseBest(candidates))
        assertEquals(1, chooseBest(listOf(Candidate("一"), Candidate("二", 0.9f))))
        assertEquals(-1, chooseBest(emptyList()))
    }

    @Test fun generationRetriesAtMostFourTimesBeforeFailing() = withServer { server ->
        val modelCalls = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/chat/completions" -> {
                    modelCalls.incrementAndGet()
                    chatResponse("not json")
                }
                else -> MockResponse().setResponseCode(500).setBody("temporary")
            }
        }

        assertThrows(PolishGenerationException::class.java) {
            runBlocking { polisher(server).polish(request(server, jevEnabled = true)) }
        }
        assertEquals(4, modelCalls.get())
    }

    @Test fun jevFailureRetriesFourTimesThenKeepsCandidatesUnranked() = withServer { server ->
        val jevCalls = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/chat/completions" -> chatResponse("[\"第一候选\",\"第二候选\"]")
                else -> {
                    jevCalls.incrementAndGet()
                    MockResponse().setBody("invalid JSON")
                }
            }
        }

        val result = runBlocking { polisher(server).polish(request(server, jevEnabled = true)) }

        assertEquals(4, jevCalls.get())
        assertEquals(0, result.bestIndex)
        assertEquals(listOf("第一候选", "第二候选"), result.candidates.map { it.text })
        assertTrue(result.candidates.all { it.probability == null })
        assertTrue(result.warnings.single().contains("JEV 评估失败"))
    }

    @Test fun callsConfiguredModelAndJevEndpointsAndRanksReturnedProbabilities() = withServer { server ->
        val modelBody = AtomicInteger()
        val jevBody = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/v1/chat/completions" -> {
                    modelBody.set(request.body.readUtf8().let { body ->
                        val messages = JSONObject(body).getJSONArray("messages")
                        assertEquals(2, messages.length())
                        assertEquals("当前结果文本", messages.getJSONObject(1).getString("content"))
                        1
                    })
                    chatResponse("[\"第一候选\",\"第二候选\"]")
                }
                "/v1/systemone" -> {
                    val body = request.body.readUtf8()
                    assertEquals("jev-secret", request.getHeader("Authorization")?.removePrefix("Bearer "))
                    assertTrue(body.contains("当前结果文本"))
                    jevBody.set(1)
                    jevResponse("", JSONObject().put("candidate_1", 0.2).put("candidate_2", 0.8))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        val result = runBlocking { polisher(server).polish(request(server, jevEnabled = true)) }

        assertEquals(1, modelBody.get())
        assertEquals(1, jevBody.get())
        assertEquals(1, result.bestIndex)
        assertEquals(0.8f, result.candidates[1].probability!!, 0.001f)
    }

    @Test fun explicitJevRejectionFallsBackToCandidateOne() = withServer { server ->
        server.enqueue(chatResponse("[\"第一候选\",\"第二候选\"]"))
        server.enqueue(jevResponse("none", JSONObject().put("candidate_1", 0.2).put("candidate_2", 0.8)))

        val result = runBlocking { polisher(server).polish(request(server, jevEnabled = true)) }

        assertEquals(0, result.bestIndex)
        assertTrue(result.warnings.single().contains("回退到第 1 条"))
        assertEquals(0.8f, result.candidates[1].probability!!, 0.001f)
    }

    @Test fun absentJevProbabilityStaysNull() = withServer { server ->
        server.enqueue(chatResponse("[\"第一候选\",\"第二候选\"]"))
        server.enqueue(jevResponse("candidate_2", null))

        val result = runBlocking { polisher(server).polish(request(server, jevEnabled = true)) }

        assertEquals(1, result.bestIndex)
        assertNull(result.candidates[0].probability)
        assertNull(result.candidates[1].probability)
        assertEquals(2, server.requestCount)
    }

    @Test fun closingCancellationCancelsThePendingModelCall() = withServer { server ->
        server.enqueue(chatResponse("[\"第一候选\",\"第二候选\"]").setBodyDelay(250, TimeUnit.MILLISECONDS))
        runBlocking {
            val job = launch(Dispatchers.Default) { polisher(server).polish(request(server, jevEnabled = false)) }
            assertTrue(server.takeRequest(10, TimeUnit.SECONDS) != null)
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
        }
    }

    @Test fun polishSettingsAndDrawerKeepManualSendAndDefaultOff() {
        val settings = File("src/main/java/dev/jev/wechatmood/ui/ReplySettingsUi.kt").readText()
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerController.kt").readText()
        val view = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()

        assertFalse(PolishConfig().enabled)
        assertFalse(PolishConfig().directSend)
        assertTrue(settings.contains("polishEnabled"))
        assertTrue(view.contains("action(\"润色\""))
        assertTrue(view.contains("action(\"复制这条\""))
        assertTrue(view.contains("action(\"一键发送\""))
        assertTrue(view.contains("Jev 概率"))
        assertTrue(drawer.contains("drawer.onSend { sendSelectedReply() }"))
        assertTrue(drawer.contains("selectedPolishIndex = if (config.directSend) result.bestIndex else null"))
        assertFalse(drawer.contains("if (config.directSend) sendSelectedReply()"))
    }

    private fun polisher(server: MockWebServer): ReplyPolish {
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        return ReplyPolish(
            ReplyHttpClient(client = client, recordUsage = { _, _ -> }, sessionCache = null),
            JevEvaluationClient(client),
        )
    }

    private fun request(server: MockWebServer, jevEnabled: Boolean) = PolishRequest(
        "当前结果文本",
        ReplySettings.fromInput(server.url("/v1/chat/completions").toString(), "model-key", "chat-model"),
        PolishConfig(enabled = true, variantCount = 2, jevEnabled = jevEnabled,
            jevEndpoint = server.url("/v1/systemone").toString(), jevKey = "jev-secret", jevModel = "test-model"),
    )

    private fun chatResponse(content: String) = MockResponse().setBody(JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
        .toString())

    private fun jevResponse(choice: String, probabilities: JSONObject?) = MockResponse().setBody(JSONObject()
        .put("answers", JSONObject().put("best_candidate", JSONObject()
            .put("type", "choice").put("choice", choice).apply { probabilities?.let { put("probabilities", it) } }))
        .toString())

    private inline fun <T> withServer(block: (MockWebServer) -> T): T {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        return try { block(server) } finally { server.shutdown() }
    }
}
