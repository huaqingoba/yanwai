package dev.jev.wechatmood.reply

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import dev.jev.wechatmood.analysis.AnalysisThinking
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.memory.MemoryTurn
import dev.jev.wechatmood.usage.TokenUsage
import dev.jev.wechatmood.usage.UsageScope
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import org.json.JSONObject

class ReplyHttpClient(private val client: Call.Factory = dev.jev.wechatmood.core.HttpClients.shared.newBuilder()
    .connectTimeout(15, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build(),
    private val recordUsage: (String, TokenUsage) -> Unit = UsageScope.app("模型检测").recorder(),
    private val sessionCache: ReplyConversationCache? = ReplyConversationCache.shared,
    private val observer: Observer? = null,
    private val readAmbient: suspend () -> ReplyAmbient = ModulePrefs::replyAmbient) {
    interface Observer {
        fun begin(attempt: Int, dispatchState: () -> String): Trace
        interface Trace : AutoCloseable {
            fun event(stage: String)
            fun error(error: Throwable)
        }
    }

    private fun dispatchState(): String = (client as? OkHttpClient)?.dispatcher?.let {
        "running=${it.runningCallsCount()} queued=${it.queuedCallsCount()} per_host=${it.maxRequestsPerHost}"
    } ?: "dispatcher=custom"

    private suspend fun ReplyContext.withCurrentWeather(): ReplyContext {
        val current = readAmbient()
        return if (ambient == current) this else copy(ambient = current)
    }

    suspend fun generate(settings: ReplySettings, context: ReplyContext, draft: String, direction: String,
        knowledge: String, previous: String = "", focusMessageId: Long? = null,
        relationship: ReplyRelationship = ReplyRelationship.UNSPECIFIED, customRelationship: String = "",
        generalStyle: String = "", memory: MemoryTurn? = null, accountScope: String = ""): ReplySuggestion {
        check(settings.isConfigured) { "请先在言外的「回复建议」中保存地址、API Key 和模型名" }
        val effectiveFocusMessageId = context.focusWindow?.focusMessageId ?: focusMessageId
        val activeMemory = memory?.forReply()?.takeIf { it.known.isNotEmpty() }
        // 联系人专属口吻为空、通用口吻非空时，真正进系统提示词的是通用口吻；
        // 缓存键里的口吻指纹也要按「实际生效的口吻」算，否则改了通用口吻还会命中旧前缀。
        // 两者都为空时 styled 与 context 相同，键与请求体都不变。
        val current = context.withCurrentWeather().enforceFocusCharacterBudget()
        val styled = if (current.personalStyle.isBlank() && generalStyle.isNotBlank())
            current.copy(personalStyle = generalStyle) else current
        // 先看同会话前缀能不能复用；任何不确定都退回下面的一次性完整请求。
        // A continuation replays its entire first request. Keep weather out of reusable prefixes.
        val cache = sessionCache.takeIf { !styled.momentsMode && styled.targetImage == null &&
            styled.ambient.city.isBlank() && styled.ambient.weather == null }
        val key = cache?.keyFor(settings, styled, relationship, customRelationship,
            activeMemory?.fingerprint().orEmpty(), accountScope, effectiveFocusMessageId)
        if (cache != null && key != null) {
            val continuation = cache.tryContinuation(key, settings, styled, draft, direction, knowledge, previous, effectiveFocusMessageId,
                includeCoach = true)
            if (continuation != null) {
                var assistantContent = ""
                try {
                    val generated = generateReply(settings, continuation.payload)
                    assistantContent = generated.assistantContent
                    cache.recordContinuation(key, continuation, assistantContent)
                    return generated.suggestion
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    // 续写失败就作废这段前缀，本次按续写请求的错误返回；下一次自动回到完整请求。
                    // 现在已有 ReplyRequestFailure 区分类型，但本机仍不做原地重试：
                    // 非流式重发会把同一段聊天再上传一次并再计一次费，宁可让用户看到类型化提示后手动重试。
                    cache.invalidate(key)
                    throw error
                }
            }
        }
        val payload = ReplyProtocol.payload(settings, styled, draft, direction, knowledge, previous, effectiveFocusMessageId,
            relationship, customRelationship, generalStyle, activeMemory, includeCoach = true)
        var assistantContent = ""
        val generated = try {
            generateReply(settings, payload).also { assistantContent = it.assistantContent }
        } catch (error: ReplyRequestFailure) {
            if (!styled.momentsMode || styled.targetImages.isEmpty() && styled.targetImage == null ||
                error.kind != ReplyFailureKind.IMAGE_UNSUPPORTED) throw error
            val textOnly = styled.copy(targetImage = null, targetImages = emptyList(), momentsImageUnavailable = true)
            val fallback = ReplyProtocol.payload(settings, textOnly, draft, direction, knowledge, previous, effectiveFocusMessageId,
                relationship, customRelationship, generalStyle, activeMemory, includeCoach = true)
            generateReply(settings, fallback).let { result ->
                result.copy(suggestion = result.suggestion.copy(imageFallback = true,
                    reason = listOf(result.suggestion.reason, "当前模型不支持图片，已改用朋友圈文字和可见评论生成。")
                        .filter(String::isNotBlank).joinToString(" ")))
            }
        }
        if (cache != null && key != null) cache.recordInitial(key, payload, styled, assistantContent)
        return generated.suggestion
    }

    private data class GeneratedReply(val suggestion: ReplySuggestion, val assistantContent: String)
    private data class Candidate(val text: String, val coaching: ReplyCoaching?)

    /** Parse a normal successful answer, then make at most one completion call for missing alternatives. */
    private suspend fun generateReply(settings: ReplySettings, payload: JSONObject): GeneratedReply {
        var assistantContent = ""
        val initial = request(settings, payload) { body ->
            assistantContent = runCatching { ReplyProtocol.responseObject(body).toString() }.getOrDefault("")
            ReplyProtocol.parse(body, settings.variants)
        }
        val requested = settings.variants
        if (requested <= 1) return GeneratedReply(initial, assistantContent)

        val candidates = mutableListOf<Candidate>()
        fun add(suggestion: ReplySuggestion) {
            suggestion.parts.forEachIndexed { index, part ->
                val trimmed = part.trim()
                if (trimmed.isNotEmpty() && candidates.none { it.text == trimmed }) {
                    candidates += Candidate(trimmed, suggestion.coaching.getOrNull(index))
                }
            }
        }
        add(initial)
        val remaining = requested - candidates.size
        if (remaining <= 0) {
            val kept = candidates.take(requested)
            val coaching = if (kept.any { it.coaching != null }) kept.map { it.coaching } else emptyList()
            return GeneratedReply(initial.copy(parts = kept.map { it.text }, coaching = coaching), assistantContent)
        }

        var completionParsed = false
        try {
            val supplementPayload = completionPayload(payload, assistantContent, candidates.map { it.text }, requested, remaining)
            val supplement = request(settings, supplementPayload) { body ->
                ReplyProtocol.parseSupplement(body, remaining)
            }
            completionParsed = true
            add(supplement)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Exception) {
            // A completion failure must not discard the valid candidates from the first response.
        }

        val kept = candidates.take(requested)
        val short = kept.size < requested
        val reason = if (short) {
            MoodLog.i("REPLY_VARIANTS_SHORT result=${kept.size} requested=$requested")
            val note = "本次模型只返回 ${kept.size}/$requested 条候选"
            val separatorLength = if (initial.reason.isBlank()) 0 else 1
            val prefixLength = (2000 - note.length - separatorLength).coerceAtLeast(0)
            listOf(initial.reason.take(prefixLength).trimEnd(), note)
                .filter(String::isNotBlank).joinToString(" ")
        } else initial.reason
        val coaching = if (kept.any { it.coaching != null }) kept.map { it.coaching } else emptyList()
        val result = initial.copy(parts = kept.map { it.text }, reason = reason, coaching = coaching)
        val cachedAssistant = if (completionParsed) assistantJson(result).toString() else assistantContent
        return GeneratedReply(result, cachedAssistant)
    }

    private fun completionPayload(payload: JSONObject, assistantContent: String, candidates: List<String>,
        requested: Int, remaining: Int): JSONObject {
        val copy = JSONObject(payload.toString())
        val messages = copy.optJSONArray("messages") ?: error("Reply payload has no messages")
        messages.put(JSONObject().put("role", "assistant").put("content",
            assistantContent.ifBlank { JSONObject().put("replies", org.json.JSONArray(candidates)).toString() }))
        val supplied = org.json.JSONArray(candidates)
        val instruction = "上一轮只返回了 ${candidates.size} 条不同候选，还差 $remaining 条才能达到请求的 $requested 条。" +
            "已给候选如下：${JSONObject().put("replies", supplied)}。请不要重复或改写这些候选，只补充新的 $remaining 条。" +
            "沿用原任务与口吻，回复只能是同一 JSON 格式的对象，包含 replies 数组（1 到 $remaining 条新候选）和简短 reason；coaching 可以省略。"
        messages.put(JSONObject().put("role", "user").put("content", instruction))
        return copy
    }

    private fun assistantJson(suggestion: ReplySuggestion): JSONObject = JSONObject()
        .put("replies", org.json.JSONArray(suggestion.parts))
        .put("reason", suggestion.reason)
        .apply {
            if (suggestion.coaching.isNotEmpty()) put("coaching", org.json.JSONArray().also { rows ->
                suggestion.coaching.forEach { rows.put(it?.json() ?: JSONObject.NULL) }
            })
        }

    suspend fun findTopics(settings: ReplySettings, context: ReplyContext, draft: String, notes: String,
        knowledge: String, relationship: ReplyRelationship, time: TopicTimeContext,
        previous: List<TopicSuggestion> = emptyList(), customRelationship: String = "",
        memory: MemoryTurn? = null): List<TopicSuggestion> {
        check(settings.isConfigured) { "请先配置回复模型" }
        val current = context.withCurrentWeather().enforceFocusCharacterBudget()
        val activeMemory = memory?.forReply()?.takeIf { it.hasContext }
        return request(settings, TopicProtocol.payload(settings, current, draft, notes, knowledge, relationship, time,
            previous, customRelationship, activeMemory), TopicProtocol::parse)
    }

    internal suspend fun <T> request(settings: ReplySettings, payload: JSONObject, parse: (String) -> T): T =
        request(settings, payload, singleAttempt = false, parse = parse)

    internal suspend fun <T> request(settings: ReplySettings, payload: JSONObject, singleAttempt: Boolean,
        allowTruncated: Boolean = false, attempt: Int = 1, parse: (String) -> T): T {
        currentCoroutineContext().ensureActive()
        val trace = observer?.begin(attempt, ::dispatchState)
        try {
            // A single-attempt caller hands off its fresh payload, which can contain the full loaded page.
            // Reply callers retain their payload for cache continuations and compatibility retries.
            val initial = AnalysisThinking.apply(settings, if (singleAttempt) payload else JSONObject(payload.toString()))
            var response = exchange(settings, initial, singleAttempt, trace)
            currentCoroutineContext().ensureActive()
            val fallback = AnalysisThinking.fallbackPayload(settings, initial, response.code, response.body, allowRetry = !singleAttempt)
            if (fallback != null) {
                currentCoroutineContext().ensureActive()
                // Exactly one downgrade attempt; don't reapply controls or retry the second response.
                response = exchange(settings, fallback, trace = trace)
            }
            currentCoroutineContext().ensureActive()
            // Body fully received. Keep this separate from parsing/validation and their retry.
            trace?.event("done http=${response.code}")
            if (response.code !in 200..299) throw ReplyRequestFailure.ofBody(response.code, response.body)
            // Profile learning owns recovery and splitting; other callers still reject truncated output.
            if (!allowTruncated && finishReason(response.body) == "length") throw ReplyRequestFailure(ReplyFailureKind.TRUNCATED)
            val result = try {
                parse(response.body)
            } catch (e: ReplyRequestFailure) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
            }
            trace?.event("parsed")
            return result
        } catch (error: Throwable) {
            trace?.error(error)
            throw error
        } finally { trace?.close() }
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun finishReason(body: String): String? = runCatching {
        val choice = JSONObject(body).getJSONArray("choices").getJSONObject(0)
        if (choice.isNull("finish_reason")) null else choice.optString("finish_reason")
    }.getOrNull()

    private suspend fun exchange(settings: ReplySettings, payload: JSONObject, singleAttempt: Boolean = false,
        trace: Observer.Trace? = null): HttpResult =
        suspendCancellableCoroutine { continuation ->
            dev.jev.wechatmood.core.CredentialEndpoint.requireAllowed(settings.endpoint)
            val json = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
            // OkHttp can otherwise repeat a POST, e.g. on HTTP 503 with Retry-After: 0.
            val body = if (!singleAttempt) json else object : RequestBody() {
                override fun contentType() = json.contentType()
                override fun contentLength() = json.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: okio.BufferedSink) = json.writeTo(sink)
            }
            val call = client.newCall(Request.Builder().url(settings.endpoint).header("Authorization", "Bearer ${settings.apiKey}")
                .post(body).build())
            continuation.invokeOnCancellation { call.cancel() }
            // enqueue() can wait in the shared Dispatcher before OkHttp starts callTimeout.
            trace?.event("enqueue ${dispatchState()}")
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(
                        ReplyRequestFailure(ReplyFailureKind.NETWORK).also { it.initCause(e) })
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching { response.use {
                        trace?.event("headers http=${it.code}")
                        // Keep bounded error details for classification (notably 403 quota), never for display.
                        if (!it.isSuccessful && it.code !in setOf(400, 415, 422)) {
                            val raw = runCatching { it.peekBody(8192).string() }.getOrDefault("")
                            record(settings, raw)
                            return@use HttpResult(it.code, raw)
                        }
                        val source = it.body?.source()
                        val limit = if (it.isSuccessful) 1024 * 1024L else 64 * 1024L
                        source?.request(limit + 1)
                        if (it.isSuccessful) {
                            if (source == null) throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
                            if (source.buffer.size > limit) throw ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
                        }
                        // Error bodies are bounded and only inspected for compatibility, never exposed in UI/logs.
                        val body = source?.readUtf8(minOf(source.buffer.size, limit)).orEmpty()
                        record(settings, body)
                        HttpResult(it.code, body)
                    } }.recoverCatching { error ->
                        throw when (error) {
                            is ReplyRequestFailure -> error
                            is IOException -> ReplyRequestFailure(ReplyFailureKind.NETWORK).also { it.initCause(error) }
                            else -> ReplyRequestFailure(ReplyFailureKind.MODEL_OUTPUT)
                        }
                    }
                    if (continuation.isActive) continuation.resumeWith(result)
                }
            })
        }

    /** 记账失败绝不能改变这次请求的结果，所以单层 runCatching。 */
    private fun record(settings: ReplySettings, body: String) {
        runCatching { recordUsage(settings.model, usageOf(body)) }
    }

    /**
     * 只读响应体里的 `usage`：非流式 chat/completions 会带顶层 usage，
     * DeepSeek 用 prompt_cache_hit_tokens、OpenAI 用 prompt_tokens_details.cached_tokens，[TokenUsage.update] 两者都认。
     * 没有任何 usage 字段（部分代理不返回）时记一条空计数的调用，至少让「调用次数」可查。
     */
    private fun usageOf(body: String): TokenUsage {
        val usage = runCatching { JSONObject(body).optJSONObject("usage") }.getOrNull()
        return TokenUsage().update(usage)
    }
}
