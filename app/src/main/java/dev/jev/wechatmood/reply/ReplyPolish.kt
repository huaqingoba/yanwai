package dev.jev.wechatmood.reply

import org.json.JSONArray
import dev.jev.wechatmood.core.CredentialEndpoint
import dev.jev.wechatmood.core.HttpClients
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class PolishConfig(
    val enabled: Boolean = false,
    val directSend: Boolean = false,
    val variantCount: Int = 3,
    val prompt: String = "",
    val preset: String = DEFAULT_PRESET,
    val jevEnabled: Boolean = false,
    val jevEndpoint: String = DEFAULT_JEV_ENDPOINT,
    val jevKey: String = "",
    val jevModel: String = DEFAULT_JEV_MODEL,
) {
    val normalizedVariantCount: Int get() = variantCount.coerceIn(MIN_VARIANTS, MAX_VARIANTS)

    fun normalized() = copy(
        variantCount = normalizedVariantCount,
        prompt = prompt.take(MAX_PROMPT_LENGTH),
        preset = preset.takeIf(PRESETS::containsKey) ?: DEFAULT_PRESET,
        jevEndpoint = jevEndpoint.trim(),
        jevKey = jevKey.trim(),
        jevModel = jevModel.trim(),
    )

    fun effectivePrompt(): String = buildString {
        append(PRESETS[preset] ?: PRESETS.getValue(DEFAULT_PRESET))
        prompt.trim().takeIf(String::isNotEmpty)?.let { append("\n\n补充要求：").append(it) }
    }

    override fun toString(): String = "PolishConfig(enabled=$enabled, directSend=$directSend, " +
        "variantCount=$variantCount, promptLength=${prompt.length}, preset=$preset, " +
        "jevEnabled=$jevEnabled, jevEndpoint=$jevEndpoint, jevKey=<redacted>, jevModel=$jevModel)"

    companion object {
        const val KEY_ENABLED = "reply_polish_enabled"
        const val KEY_DIRECT_SEND = "reply_polish_direct_send"
        const val KEY_VARIANT_COUNT = "reply_polish_variant_count"
        const val KEY_PROMPT = "reply_polish_prompt"
        const val KEY_PRESET = "reply_polish_preset"
        const val KEY_JEV_ENABLED = "reply_polish_jev_enabled"
        const val KEY_JEV_ENDPOINT = "jev_endpoint"
        const val KEY_JEV_KEY = "jev_api_key"
        const val KEY_JEV_MODEL = "jev_model"
        const val MIN_VARIANTS = 2
        const val MAX_VARIANTS = 5
        const val DEFAULT_VARIANTS = 3
        const val MAX_PROMPT_LENGTH = 4000
        const val DEFAULT_PRESET = "默认"
        const val DEFAULT_JEV_ENDPOINT = "https://system-one.dev/v1/systemone"
        const val DEFAULT_JEV_MODEL = ""
        const val MAX_ATTEMPTS = 4

        val PRESETS = linkedMapOf(
            "默认" to "自然表达原意，不添加未经提供的事实。",
            "简洁" to "表达简洁直接，删除重复和冗余，不改变原意。",
            "礼貌" to "表达礼貌得体、尊重对方，不显得生硬或过度客套。",
            "专业" to "表达清晰、稳重、专业，不夸大承诺或添加事实。",
            "幽默" to "在不冒犯、不改变原意的前提下，表达轻松自然，带一点恰当幽默。",
            "温柔" to "表达温和、体贴、真诚，避免施压或过度煽情。",
        )

        fun load(read: (String) -> String?, readBoolean: (String, Boolean) -> Boolean,
            readInt: (String, Int) -> Int): PolishConfig = PolishConfig(
            enabled = readBoolean(KEY_ENABLED, false),
            directSend = readBoolean(KEY_DIRECT_SEND, false),
            variantCount = readInt(KEY_VARIANT_COUNT, DEFAULT_VARIANTS),
            prompt = read(KEY_PROMPT).orEmpty(),
            preset = read(KEY_PRESET) ?: DEFAULT_PRESET,
            jevEnabled = readBoolean(KEY_JEV_ENABLED, false),
            jevEndpoint = read(KEY_JEV_ENDPOINT) ?: DEFAULT_JEV_ENDPOINT,
            jevKey = read(KEY_JEV_KEY).orEmpty(),
            jevModel = read(KEY_JEV_MODEL) ?: DEFAULT_JEV_MODEL,
        ).normalized()
    }
}

data class PolishRequest(val text: String, val settings: ReplySettings, val config: PolishConfig)
data class Candidate(val text: String, val probability: Float? = null)
data class PolishResult(val candidates: List<Candidate>, val bestIndex: Int, val warnings: List<String>)

class PolishGenerationException(message: String) : IllegalStateException(message)

fun estimateLength(text: String): Int = text.codePointCount(0, text.length)

/** Returns the sanitized candidate, or null when the model output violates a hard boundary. */
fun validateCandidate(text: String, original: String): String? {
    val cleaned = buildString(text.length) {
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (Character.isISOControl(codePoint)) append(' ') else appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
        }
    }.trim()
    if (cleaned.isEmpty() || estimateLength(cleaned) > estimateLength(original) * 2 + 40) return null
    if (cleaned.startsWith("以下是") || cleaned.startsWith("以下为")) return null
    if (isWrappedInQuotes(cleaned)) return null
    return cleaned
}

private fun isWrappedInQuotes(text: String): Boolean = text.length >= 2 && when {
    text.first() == '"' && text.last() == '"' -> true
    text.first() == '\'' && text.last() == '\'' -> true
    text.first() == '“' && text.last() == '”' -> true
    text.first() == '‘' && text.last() == '’' -> true
    text.first() == '「' && text.last() == '」' -> true
    text.first() == '『' && text.last() == '』' -> true
    else -> false
}

/** Parses a JSON array, dropping invalid and duplicate entries without inventing replacements. */
fun parseCandidates(raw: String, original: String, requestedCount: Int): List<Candidate> {
    val value = raw.trim()
    val json = if (value.startsWith("```") && value.endsWith("```")) {
        val firstBreak = value.indexOf('\n')
        if (firstBreak < 0) value else value.substring(firstBreak + 1, value.length - 3).trim()
    } else value
    val array = JSONArray(json)
    val seen = mutableSetOf<String>()
    val candidates = mutableListOf<Candidate>()
    for (index in 0 until array.length()) {
        val candidate = (array.opt(index) as? String)?.let { validateCandidate(it, original) } ?: continue
        if (seen.add(candidate)) candidates += Candidate(candidate)
        if (candidates.size == requestedCount.coerceIn(PolishConfig.MIN_VARIANTS, PolishConfig.MAX_VARIANTS)) break
    }
    return candidates
}

fun chooseBest(candidates: List<Candidate>): Int {
    if (candidates.isEmpty()) return -1
    var bestIndex = 0
    var bestProbability = candidates.first().probability?.takeIf { it.isFinite() && it in 0f..1f }
    for (index in 1 until candidates.size) {
        val probability = candidates[index].probability?.takeIf { it.isFinite() && it in 0f..1f } ?: continue
        if (bestProbability == null || probability > bestProbability) {
            bestIndex = index
            bestProbability = probability
        }
    }
    return bestIndex
}

class ReplyPolish internal constructor(
    private val replyClient: ReplyHttpClient = ReplyHttpClient(),
    private val jevClient: JevEvaluationClient = JevEvaluationClient(),
) {
    suspend fun polish(input: PolishRequest): PolishResult {
        require(input.text.isNotBlank()) { "待润色文本不能为空" }
        require(input.settings.isConfigured) { "请先配置回复模型" }
        val config = input.config.normalized()
        val candidates = generateCandidates(input.text, input.settings, config)
        if (!config.jevEnabled) return PolishResult(candidates, 0, emptyList())
        if (config.jevEndpoint.isBlank() || config.jevKey.isBlank() || config.jevModel.isBlank()) {
            return PolishResult(candidates, 0, listOf("JEV 配置不完整，保留原序候选"))
        }

        val operationKey = UUID.randomUUID().toString()
        repeat(PolishConfig.MAX_ATTEMPTS) {
            currentCoroutineContext().ensureActive()
            try {
                val evaluation = jevClient.evaluate(config, input.text, candidates, operationKey)
                val ranked = candidates.mapIndexed { index, candidate ->
                    candidate.copy(probability = evaluation.probabilities.getOrNull(index))
                }
                if (evaluation.allRejected) {
                    return PolishResult(ranked, 0, listOf("JEV 判定所有候选均不合适，已回退到第 1 条"))
                }
                val bestIndex = evaluation.selectedIndex?.takeIf { it in ranked.indices } ?: chooseBest(ranked)
                return PolishResult(ranked, bestIndex.coerceAtLeast(0), emptyList())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        return PolishResult(candidates, 0, listOf("JEV 评估失败，保留原序候选"))
    }

    suspend fun testJev(config: PolishConfig): String {
        val normalized = config.normalized()
        require(normalized.jevEndpoint.isNotBlank() && normalized.jevKey.isNotBlank() && normalized.jevModel.isNotBlank()) {
            "请填写 JEV 地址、模型 ID 和 Key"
        }
        val candidates = listOf(Candidate("好的，我会认真考虑。"), Candidate("明白，谢谢你告诉我。"))
        val evaluation = jevClient.evaluate(normalized,
            "固定诊断示例：对方提醒我周末前回复。", candidates, UUID.randomUUID().toString())
        if (evaluation.allRejected) return "JEV 测试成功，示例候选均不合适"
        val index = evaluation.selectedIndex ?: chooseBest(candidates.mapIndexed { i, candidate ->
            candidate.copy(probability = evaluation.probabilities.getOrNull(i))
        }).coerceAtLeast(0)
        val percentage = evaluation.probabilities.getOrNull(index)?.let { "（${(it * 100).toInt()}%）" }.orEmpty()
        return "JEV 测试成功，建议第 ${index + 1} 条$percentage"
    }

    private suspend fun generateCandidates(text: String, settings: ReplySettings, config: PolishConfig): List<Candidate> {
        repeat(PolishConfig.MAX_ATTEMPTS) { attemptIndex ->
            currentCoroutineContext().ensureActive()
            try {
                val prompt = buildString {
                    append("请将用户给出的单条文本润色为 ${config.normalizedVariantCount} 个不同候选。")
                    append("不得读取或假设聊天历史，不得添加原文没有的事实。")
                    append("风格要求：").append(config.effectivePrompt())
                    append("只输出 JSON 字符串数组，不要代码围栏、编号或解释。")
                    if (attemptIndex > 0) append("本次请重新构思，确保每条都满足格式和长度要求。")
                }
                val payload = JSONObject()
                    .put("model", settings.model)
                    .put("temperature", 0.8)
                    .put("messages", JSONArray()
                        .put(JSONObject().put("role", "system").put("content", prompt))
                        .put(JSONObject().put("role", "user").put("content", text)))
                val raw = replyClient.request(settings, payload, singleAttempt = true, attempt = attemptIndex + 1) { body ->
                    JSONObject(body).getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                }
                val parsed = parseCandidates(raw, text, config.normalizedVariantCount)
                check(parsed.size == config.normalizedVariantCount) { "候选数量或内容校验未通过" }
                return parsed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        throw PolishGenerationException("润色生成失败，已达到 4 次尝试上限")
    }
}

internal data class JevEvaluation(
    val probabilities: List<Float?>,
    val selectedIndex: Int?,
    val allRejected: Boolean,
)

internal class JevEvaluationClient(
    private val client: Call.Factory = HttpClients.shared.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(75, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun evaluate(config: PolishConfig, original: String, candidates: List<Candidate>, operationKey: String): JevEvaluation {
        require(candidates.isNotEmpty())
        require(config.jevKey.isNotBlank()) { "JEV Key 未配置" }
        val endpoint = normalizeJevEndpoint(config.jevEndpoint)
        val model = config.jevModel.trim()
        require(model.isNotEmpty() && model.none(Char::isISOControl)) { "JEV 模型 ID 无效" }
        val criteria = JSONObject()
        candidates.forEachIndexed { index, candidate -> criteria.put("candidate_${index + 1}", candidate.text) }
        criteria.put("none", "所有润色候选都不合适")
        val payload = JSONObject()
            .put("model", model)
            .put("state", JSONObject().put("original", original).put("candidates", JSONArray().apply {
                candidates.forEach { put(it.text) }
            }))
            .put("questions", JSONObject().put("best_candidate", JSONObject()
                .put("type", "choice")
                .put("instructions", "选择最适合直接发送的一条润色候选。若所有候选都不合适，选择 none。")
                .put("criteria", criteria)))
        val body = payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer ${config.jevKey}")
            .header("Idempotency-Key", operationKey)
            .post(body)
            .build()
        return parseJevEvaluation(execute(request), candidates.size)
    }

    private suspend fun execute(request: Request): String = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, error: IOException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        val body = it.body?.string().orEmpty()
                        if (!it.isSuccessful) throw IOException("JEV HTTP ${it.code}")
                        body
                    }
                }
                if (!continuation.isActive) return
                result.fold(continuation::resume, continuation::resumeWithException)
            }
        })
    }
}

internal fun normalizeJevEndpoint(value: String): String {
    val url = value.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("JEV 地址无效")
    require(url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null) {
        "JEV 地址不能包含账号密码、查询参数或锚点"
    }
    val base = url.toString().trimEnd('/')
    val path = url.encodedPath.trimEnd('/')
    val endpoint = when {
        path.isEmpty() -> "$base/v1/systemone"
        path.endsWith("/v1") -> "$base/systemone"
        else -> base
    }
    CredentialEndpoint.requireAllowed(endpoint)
    return endpoint
}

internal fun parseJevEvaluation(body: String, candidateCount: Int): JevEvaluation {
    val answer = JSONObject(body).getJSONObject("answers").getJSONObject("best_candidate")
    require(answer.optString("type") == "choice") { "JEV 未返回 Choice 结果" }
    val choice = answer.optString("choice").takeIf(String::isNotBlank)
    val probabilities = parseProbabilities(answer.opt("probabilities"), candidateCount)
    val selectedIndex = choice?.let { key ->
        if (key == "none") null else key.removePrefix("candidate_").toIntOrNull()?.minus(1)
    }?.takeIf { it in 0 until candidateCount }
    val allRejected = choice == "none"
    require(allRejected || selectedIndex != null || probabilities.any { it != null }) { "JEV 未返回候选选择或概率" }
    return JevEvaluation(probabilities, selectedIndex, allRejected)
}

private fun parseProbabilities(value: Any?, candidateCount: Int): List<Float?> =
    List(candidateCount) { index ->
        val raw = when (value) {
            is JSONArray -> value.opt(index)
            is JSONObject -> value.opt("candidate_${index + 1}") ?: value.opt((index + 1).toString())
            else -> null
        }
        (raw as? Number)?.toFloat()?.takeIf { it.isFinite() && it in 0f..1f }
    }
