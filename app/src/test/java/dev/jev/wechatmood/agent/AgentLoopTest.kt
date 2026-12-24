package dev.jev.wechatmood.agent

import dev.jev.wechatmood.datatools.ContactCategory
import dev.jev.wechatmood.datatools.ContactRecord
import dev.jev.wechatmood.datatools.DataQuery
import dev.jev.wechatmood.datatools.ExportFormat
import dev.jev.wechatmood.datatools.GroupActivity
import dev.jev.wechatmood.datatools.GroupMember
import dev.jev.wechatmood.datatools.GroupRecord
import dev.jev.wechatmood.datatools.MessageHit
import dev.jev.wechatmood.datatools.QueryPage
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okio.Timeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class AgentLoopTest {
    @Test fun completesWithoutToolsInOneModelRequest() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(completion(JSONObject().put("role", "assistant").put("content", "你好")))
            val result = AgentLoop().run(mutableListOf(userMessage()), settings(server), tools())
            assertEquals(AgentLoopResult.Completed("你好"), result)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun toolCallIsAppendedAndItsResultReturnsToModel() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(completion(toolMessage("wechat_search_contacts", "{\"keyword\":\"小林\"}")))
            server.enqueue(completion(JSONObject().put("role", "assistant").put("content", "找到小林")))
            val result = AgentLoop().run(mutableListOf(userMessage()), settings(server), tools())
            val firstRequest = server.takeRequest()
            val secondRequest = server.takeRequest()
            val sentMessages = JSONObject(secondRequest.body.readUtf8()).getJSONArray("messages")

            assertEquals(AgentLoopResult.Completed("找到小林"), result)
            assertTrue(JSONObject(firstRequest.body.readUtf8()).getJSONArray("tools").length() >= 7)
            assertEquals("assistant", sentMessages.getJSONObject(1).getString("role"))
            assertEquals("tool", sentMessages.getJSONObject(2).getString("role"))
            assertTrue(sentMessages.getJSONObject(2).getString("content").contains("小林"))
        }
    }

    @Test fun stopsAfterConfiguredToolRounds() = runBlocking {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(completion(toolMessage("wechat_list_groups", "{}"))) }
            val result = AgentLoop(maxSteps = 2).run(mutableListOf(userMessage()), settings(server), tools())
            assertTrue(result is AgentLoopResult.Failed)
            assertTrue((result as AgentLoopResult.Failed).message.contains("2 轮上限"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun cancellationCancelsInFlightHttpCall() = runBlocking {
        lateinit var pending: PendingCall
        val loop = AgentLoop(client = Call.Factory { request -> PendingCall(request).also { pending = it } })
        val job = launch(Dispatchers.Unconfined) {
            loop.run(mutableListOf(userMessage()), settings("https://example.invalid/v1"), tools())
        }
        assertTrue(pending.executed)
        job.cancelAndJoin()
        assertTrue(pending.cancelled)
    }

    @Test fun sendToolDoesNotCallDispatcherWithoutUiConfirmation() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(completion(toolMessage(AgentTools.SEND_TEXT,
                "{\"talker\":\"wxid_friend\",\"text\":\"你好\"}")))
            server.enqueue(completion(JSONObject().put("role", "assistant").put("content", "已取消")))
            val sends = AtomicInteger()
            val events = mutableListOf<AgentEvent>()
            val result = AgentLoop().run(mutableListOf(userMessage()), settings(server), tools { _, _ ->
                sends.incrementAndGet()
                "sent"
            }, confirmSend = { false }, onEvent = events::add)

            assertEquals(AgentLoopResult.Completed("已取消"), result)
            assertEquals(0, sends.get())
            assertTrue(events.any { it == AgentEvent.ConfirmationRequired(AgentConfirmation("wxid_friend", "你好")) })
        }
    }

    private fun settings(server: MockWebServer) = settings(server.url("/v1").toString())
    private fun settings(endpoint: String) = ReplySettings.fromInput(endpoint, "test-key", "test-model")
    private fun userMessage() = JSONObject().put("role", "user").put("content", "搜索一下")
    private fun completion(message: JSONObject) = MockResponse().setBody(JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", message))).toString())
    private fun toolMessage(name: String, args: String) = JSONObject().put("role", "assistant")
        .put("content", JSONObject.NULL)
        .put("tool_calls", JSONArray().put(JSONObject().put("id", "call-1").put("type", "function")
            .put("function", JSONObject().put("name", name).put("arguments", args))))

    private fun tools(sender: suspend (String, String) -> String = { _, _ -> "sent" }) = AgentTools(
        FakeData(), { _, _, _, _, _ -> "Download/export.csv" }, sender)

    private class PendingCall(private val request: Request) : Call {
        var cancelled = false
        var executed = false
        override fun request() = request
        override fun execute(): okhttp3.Response = error("Use enqueue")
        override fun enqueue(responseCallback: Callback) { executed = true }
        override fun cancel() { cancelled = true }
        override fun isExecuted() = executed
        override fun isCanceled() = cancelled
        override fun timeout() = Timeout.NONE
        override fun clone(): Call = PendingCall(request)
    }

    private class FakeData : AgentDataSource {
        override suspend fun contacts(category: ContactCategory, keyword: String, offset: Int, limit: Int) =
            QueryPage(items = listOf(ContactRecord("wxid_xiaolin", nickname = "小林")))
        override suspend fun groups(keyword: String, offset: Int, limit: Int) = QueryPage<GroupRecord>()
        override suspend fun members(chatroomId: String, offset: Int, limit: Int) = QueryPage<GroupMember>()
        override suspend fun activity(days: Int, chatroomId: String?, offset: Int, limit: Int) = QueryPage<GroupActivity>()
        override suspend fun messages(query: DataQuery) = QueryPage<MessageHit>()
    }
}
