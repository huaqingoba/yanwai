package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.hook.AnalysisCardContent
import dev.jev.wechatmood.hook.MessageContext
import dev.jev.wechatmood.hook.MessageMetadata
import dev.jev.wechatmood.reply.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class VisualMessageTest {
    private val uri = "data:image/jpeg;base64,/9j/2Q=="
    private val sticker = MessageMetadata(47, 0, "<emoji>private-file-token</emoji>", "friend", 21, 2000)
    private fun input(row: MessageMetadata) = MessageContext.collect(row, 0) { null }!!
        .copy(accountScope = AnalysisCacheKey.digest("account"))
    private val target = input(sticker).copy(imageDataUri = uri)
    private val llm = ReplySettings.fromInput("https://example.test/v1", "fake", "test")
    private fun settings(config: ReplySettings, source: EmotionSource) = RuntimeSettings(1, false,
        ApiSettings.fromInput(ApiSettings.DEFAULT_ENDPOINT, "fake"), "install",
        intent = IntentSettings(IntentRoute.LLM, config), emotion = EmotionSettings(source, reuseContext = true))
    private fun response(content: String) = MockResponse().setBody(JSONObject().put("choices", JSONArray()
        .put(JSONObject().put("finish_reason", "stop").put("message", JSONObject().put("content", content)))).toString())
    private val reading = """{"emotion":"平静","intent":"可能在打招呼","concern":"期待回应","tone":"平和"}"""

    private fun MockWebServer.user(): JSONObject = JSONObject(takeRequest(2, TimeUnit.SECONDS)!!.body.readUtf8())
        .getJSONArray("messages").getJSONObject(1)
    private fun visualEvidence(user: JSONObject): JSONObject {
        val parts = user.getJSONArray("content")
        assertEquals(2, parts.length())
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        assertEquals(uri, parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertEquals("text", parts.getJSONObject(0).getString("type"))
        return JSONObject(parts.getJSONObject(0).getString("text"))
    }

    @Test fun imageCacheKeysSeparateImagesAccountsAndLiteralPlaceholders() {
        val config = settings(llm, EmotionSource.LLM)
        assertTrue(AnalysisAccountIdentity.matches(target, sticker))
        assertFalse(AnalysisAccountIdentity.matches(target, sticker.copy(type = 3)))
        val other = input(sticker.copy(messageId = 22))
        val literal = input(sticker.copy(type = 1, content = "[图片]"))
        for (different in listOf(other, literal, target.copy(accountScope = AnalysisCacheKey.digest("other")))) {
            assertNotEquals(target.key, different.key)
            assertNotEquals(AnalysisCacheKey.of(target, config), AnalysisCacheKey.of(different, config))
        }
        assertEquals(target.key, target.copy(imageDataUri = null).key)
        assertTrue(AnalysisCacheKey.legacyKeys(target, config).isEmpty())
    }

    @Test fun bothAnalysisLlmRoutesSendTheTargetPixelsAndKeepJevTextOnly() = runBlocking {
        MockWebServer().use { server ->
            val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "fake", "vision")
            val client = ReplyHttpClient(recordUsage = { _, _ -> })
            val store = AnalysisSessionStore()
            for (source in listOf(EmotionSource.LLM, EmotionSource.JEV)) {
                server.enqueue(response(reading))
                val mood = AnalysisRouter.analyze(target, settings(cfg, source), { payload ->
                    assertEquals(EmotionSource.JEV, source)
                    assertEquals("[图片]", payload.getJSONObject("state").getString("message"))
                    assertFalse(payload.toString().contains("base64"))
                    JevFixtures.reply(payload)
                }, { config, full ->
                    store.exchange(target, config, full, true, source == EmotionSource.LLM, { true }) {
                        client.request(config, it) { body -> body }
                    }
                })
                assertFalse(mood.intentFailed)
                val evidence = visualEvidence(server.user())
                assertEquals(sticker.messageId, evidence.getLong("message_id"))
                assertEquals("attached_image", evidence.getString("message_source"))
                assertFalse(evidence.toString().contains("private-file-token"))
                assertFalse(evidence.toString().contains("[图片]"))
            }
        }
    }

    @Test fun onlyAnExplicitImageRejectionRetriesAnalysisAsText() = runBlocking {
        MockWebServer().use { server ->
            val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "fake", "text")
            val client = ReplyHttpClient(recordUsage = { _, _ -> })
            suspend fun analyze() = AnalysisRouter.analyze(target, settings(cfg, EmotionSource.LLM), { error("JEV") },
                { config, payload -> client.request(config, payload) { it } })
            server.enqueue(MockResponse().setResponseCode(415).setBody("""{"error":{"code":"image_input_not_supported"}}"""))
            server.enqueue(response(reading))
            val mood = analyze()
            assertFalse(mood.intentFailed)
            assertTrue(AnalysisCardContent.lines(mood, CardDisplaySettings()).any { it.text.contains("仅收到文字") })
            visualEvidence(server.user())
            val fallback = JSONObject(server.user().getString("content"))
            assertEquals("[图片]", fallback.getString("message"))
            server.enqueue(MockResponse().setResponseCode(401))
            val error = runCatching { analyze() }.exceptionOrNull() as ReplyRequestFailure
            assertEquals(ReplyFailureKind.AUTH, error.kind)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun focusedImageAloneCanGenerateAndWarmTextContinuationsCannotDropIt() = runBlocking {
        MockWebServer().use { server ->
            val cfg = ReplySettings.fromInput(server.url("/v1").toString(), "fake", "vision")
            val client = ReplyHttpClient(recordUsage = { _, _ -> }, sessionCache = ReplyConversationCache())
            val text = ReplyContext("friend", listOf(ReplyMessage(20, "我", 1000, "你好")))
            val focus = ReplyImage(sticker.messageId, sticker.speaker(), sticker.createdAt, uri)
            val imageOnly = ReplyContext.collect("friend", listOf(sticker), targetImage = focus)
            assertEquals(0, imageOnly.omittedMedia)
            val historicalText = MessageMetadata(1, 0, "你好", "friend", 20, 1000)
            val db = ReplyHistoryQuery { sql, _ -> if (sql.contains("msgId = ?")) listOf(sticker) else listOf(historicalText) }
            val fromHistory = ReplyHistoryReader.read(imageOnly, listOf(db))
            assertEquals(ReplyContextSource.LOCAL_HISTORY, fromHistory.source)
            assertSame(focus, fromHistory.targetImage)
            val selection = ReplyHistorySelection("friend")
            assertTrue(selection.complete(selection.begin(imageOnly.requestedMessages), imageOnly, "friend"))
            for (context in listOf(text, text.copy(targetImage = imageOnly.targetImage), selection.context!!)) {
                server.enqueue(response("""{"replies":["你好"],"reason":"打招呼"}"""))
                client.generate(cfg, context, "", "", "", focusMessageId = context.targetImage?.messageId)
                val user = server.user()
                if (context.targetImage == null) assertTrue(user.get("content") is String)
                else {
                    val evidence = visualEvidence(user)
                    assertTrue(evidence.getBoolean("media_included"))
                    assertEquals(sticker.messageId, evidence.getLong("focus_message_id"))
                    assertEquals(sticker.speaker(), evidence.getJSONObject("attached_image").getString("speaker"))
                }
            }
            server.enqueue(MockResponse().setResponseCode(422).setBody("""{"error":{"message":"unknown variant `image_url`, expected `text`"}}"""))
            val failure = runCatching { client.generate(cfg, imageOnly, "", "", "") }.exceptionOrNull() as ReplyRequestFailure
            assertEquals(ReplyFailureKind.IMAGE_UNSUPPORTED, failure.kind)
            visualEvidence(server.user())
            assertEquals(4, server.requestCount)
        }
    }
}
