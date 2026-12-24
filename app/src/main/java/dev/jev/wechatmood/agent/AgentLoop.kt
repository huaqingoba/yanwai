package dev.jev.wechatmood.agent

import dev.jev.wechatmood.mcp.McpToolRegistry
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class AgentConfirmation(val talker: String, val text: String)

sealed interface AgentEvent {
    data class TextDelta(val text: String) : AgentEvent
    data class ToolCallStarted(val name: String, val argumentsJson: String) : AgentEvent
    data class ToolResult(val name: String, val result: String) : AgentEvent
    data class ConfirmationRequired(val request: AgentConfirmation) : AgentEvent
    data class FinalReply(val text: String) : AgentEvent
    data class Failure(val message: String) : AgentEvent
}

sealed interface AgentLoopResult {
    data class Completed(val text: String) : AgentLoopResult
    data class Failed(val message: String) : AgentLoopResult
}

internal class AgentLoop(
    private val client: Call.Factory = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build(),
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
) {
    init { require(maxSteps > 0) }

    suspend fun run(
        messages: MutableList<JSONObject>,
        settings: ReplySettings,
        builtins: AgentTools,
        mcp: McpToolRegistry? = null,
        confirmSend: (suspend (AgentConfirmation) -> Boolean)? = null,
        onEvent: (AgentEvent) -> Unit = {},
    ): AgentLoopResult {
        if (!settings.isConfigured) return fail("请先在言外设置回复模型地址、API Key 和模型名", onEvent)
        val definitions = JSONArray().apply {
            builtins.tools.forEach { put(it.openAiDefinition()) }
            mcp?.tools?.forEach { tool -> put(JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", tool.name)
                    .put("description", tool.description).put("parameters", tool.inputSchema))) }
        }
        return try {
            repeat(maxSteps) {
                val body = JSONObject()
                    .put("model", settings.model)
                    .put("messages", JSONArray(messages))
                if (definitions.length() > 0) body.put("tools", definitions).put("tool_choice", "auto")
                val response = request(settings, body)
                val choice = response.optJSONArray("choices")?.optJSONObject(0)
                    ?: throw AgentRequestException("模型响应格式无效")
                val assistant = choice.optJSONObject("message")
                    ?: throw AgentRequestException("模型响应缺少消息内容")
                val calls = assistant.optJSONArray("tool_calls")
                if (calls == null || calls.length() == 0) {
                    val text = assistant.optString("content").trim()
                    if (text.isBlank()) throw AgentRequestException("模型没有返回文本内容")
                    messages += JSONObject().put("role", "assistant").put("content", text)
                    emit(onEvent, AgentEvent.TextDelta(text))
                    emit(onEvent, AgentEvent.FinalReply(text))
                    return AgentLoopResult.Completed(text)
                }
                messages += JSONObject(assistant.toString())
                for (index in 0 until calls.length()) {
                    val call = calls.optJSONObject(index) ?: continue
                    val function = call.optJSONObject("function") ?: JSONObject()
                    val name = function.optString("name")
                    val args = function.optString("arguments", "{}")
                    val callId = call.optString("id")
                    emit(onEvent, AgentEvent.ToolCallStarted(name, args))
                    val result = if (name == AgentTools.SEND_TEXT) {
                        val confirmation = sendRequest(args)
                        if (confirmation == null) {
                            "发送参数无效，用户未授权发送。"
                        } else {
                            emit(onEvent, AgentEvent.ConfirmationRequired(confirmation))
                            if (confirmSend?.invoke(confirmation) != true) {
                                "用户取消了发送。"
                            } else withContext(Dispatchers.IO) { builtins.executeConfirmedSend(args) }
                        }
                    } else {
                        val builtin = builtins.tool(name)
                        when {
                            builtin != null -> runCatching { builtin.execute(args) }
                                .getOrElse { safeToolError(it) }
                            mcp?.tools?.any { it.name == name } == true -> withContext(Dispatchers.IO) { mcp.call(name, args) }
                            else -> "工具不存在或未启用"
                        }
                    }.take(MAX_TOOL_RESULT_CHARS)
                    messages += JSONObject().put("role", "tool").put("tool_call_id", callId).put("content", result)
                    emit(onEvent, AgentEvent.ToolResult(name, result))
                }
            }
            fail("工具调用达到 $maxSteps 轮上限，请继续提问。", onEvent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error.message ?: "Agent 请求失败，请稍后重试。", onEvent)
        }
    }

    private suspend fun request(settings: ReplySettings, body: JSONObject): JSONObject {
        val endpoint = settings.endpoint.trimEnd('/').let {
            if (it.endsWith("/chat/completions")) it else "$it/chat/completions"
        }
        val request = Request.Builder().url(endpoint)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .apply { if (settings.apiKey.isNotBlank()) header("Authorization", "Bearer ${settings.apiKey}") }
            .build()
        val raw = execute(client.newCall(request))
        return runCatching { JSONObject(raw) }.getOrElse { throw AgentRequestException("模型响应格式无效") }
    }

    private suspend fun execute(call: Call): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (!continuation.isActive) return
                val message = if (error is java.net.SocketTimeoutException) "模型请求超时，请稍后重试。"
                else "模型网络请求失败（${error.javaClass.simpleName}）。"
                continuation.resumeWithException(AgentRequestException(message))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) throw AgentRequestException("模型服务返回 HTTP ${it.code}")
                        val raw = it.body?.string().orEmpty()
                        if (raw.isBlank()) throw AgentRequestException("模型服务返回空响应")
                        continuation.resume(raw)
                    }
                } catch (error: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        })
    }

    private fun sendRequest(raw: String): AgentConfirmation? = runCatching {
        val args = JSONObject(raw)
        val talker = args.optString("talker").trim()
        val text = args.optString("text").trim()
        if (talker.isBlank() || text.isBlank()) null else AgentConfirmation(talker, text)
    }.getOrNull()

    private fun safeToolError(error: Throwable) = when (error) {
        is CancellationException -> throw error
        else -> "工具执行失败（${error.javaClass.simpleName}）"
    }

    private fun fail(message: String, onEvent: (AgentEvent) -> Unit): AgentLoopResult.Failed {
        emit(onEvent, AgentEvent.Failure(message))
        return AgentLoopResult.Failed(message)
    }

    private fun emit(onEvent: (AgentEvent) -> Unit, event: AgentEvent) {
        runCatching { onEvent(event) }
    }

    private class AgentRequestException(message: String) : IOException(message)

    companion object {
        const val DEFAULT_MAX_STEPS = 6
        const val MAX_TOOL_RESULT_CHARS = 8_000
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
