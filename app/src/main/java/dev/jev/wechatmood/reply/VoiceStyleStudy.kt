package dev.jev.wechatmood.reply

import android.content.Context
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemorySettings
import dev.jev.wechatmood.memory.MemoryStorage
import dev.jev.wechatmood.memory.MemoryTaskGate
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 模块内的「立即整理口吻」：把已采集到的本人文字交给 [VoiceStylePrompt]，
 * 结果写回 `MemoryStorage` 的 `ownStyle`（与自动整理共用同一字段，按联系人区分）。
 *
 * 只在设置页点击时执行；不读微信、不注册监听，失败只把异常抛给界面。
 */
internal object VoiceStyleStudy {
    private const val MAX_SAMPLES = 80
    const val DISABLED = "整理已禁用：请先打开「口吻与档案」总开关。关闭后仍可查看已有结果。"
    const val RETAINED = "关闭后仍可查看已有结果"

    /** Derive the recipient from the actual request URL, including the host for a custom service. */
    fun disclosure(config: ReplySettings): String {
        val url = config.endpoint.toHttpUrlOrNull()
        val service = if (url == null) "尚未配置" else {
            val provider = ReplyProvider.resolve(null, config.endpoint)
            val defaultPort = if (url.isHttps) 443 else 80
            val host = url.host + if (url.port == defaultPort) "" else ":${url.port}"
            if (provider == ReplyProvider.CUSTOM) "自定义服务（$host）" else "${provider.label}（$host）"
        }
        return "整理会把所选文字发给整理与报告模型：$service" + config.model.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
    }

    internal data class Material(val samples: List<String>, val prior: String)

    /** Android storage is the boundary; tests control consent, transport, and late replies. */
    internal interface Store {
        fun begin(job: Job): MemoryTaskGate.Ticket
        fun read(ticket: MemoryTaskGate.Ticket): Material
        fun beforeRequest(ticket: MemoryTaskGate.Ticket)
        fun save(ticket: MemoryTaskGate.Ticket, style: String)
        fun finish(job: Job)
    }

    /** 可学习的本人文字：已整理的范本 + 口吻队列里待整理的本人气泡。 */
    private fun samples(ctx: Context, key: String): List<String> {
        val row = MemoryStorage.row(ctx, key) ?: return emptyList()
        val saved = row.optJSONArray("ownSamples")?.let { array ->
            (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf(String::isNotBlank) }
        }.orEmpty()
        val pending = MemoryStorage.pendingDetails(ctx, key, LearningTrack.STYLE).mapNotNull { detail ->
            detail.message.takeIf { it.speaker == "我" && it.complete && it.text.isNotBlank() }?.text?.trim()
        }
        return (saved + pending).filter { it.length in 1..VoiceStylePrompt.MAX_SAMPLE }
            .distinct().takeLast(MAX_SAMPLES)
    }

    /** 需要调用方在 IO 线程执行（内部发一次 HTTP 请求）。 */
    suspend fun learn(ctx: Context, key: String): String = learn(object : Store {
        override fun begin(job: Job) = MemoryStorage.beginStyleStudy(ctx, key, job)
        override fun read(ticket: MemoryTaskGate.Ticket) = MemoryStorage.withAuthorization(ctx, ticket) {
            Material(samples(ctx, key), MemoryStorage.row(ctx, key)?.optString("ownStyle").orEmpty())
        }
        override fun beforeRequest(ticket: MemoryTaskGate.Ticket) = MemoryStorage.withAuthorization(ctx, ticket) { Unit }
        override fun save(ticket: MemoryTaskGate.Ticket, style: String) = MemoryStorage.withAuthorization(ctx, ticket) {
            MemoryStorage.updateStyle(ctx, key, style)
        }
        override fun finish(job: Job) = MemoryStorage.taskGate.finish(key, LearningTrack.STYLE, job)
    }, { MemorySettings.settings(ctx) }) { config, request ->
        ReplyHttpClient().request(config, request, singleAttempt = true) { body -> VoiceStylePrompt.parse(body) }
    }

    internal suspend fun learn(store: Store, settings: () -> ReplySettings,
        transport: suspend (ReplySettings, org.json.JSONObject) -> String): String = coroutineScope {
        val job = requireNotNull(currentCoroutineContext()[Job])
        val ticket = store.begin(job)
        try {
            currentCoroutineContext().ensureActive()
            val material = store.read(ticket)
            val config = settings()
            check(config.isConfigured) { "请先在模型配置中保存整理与报告模型，或配置回复模型以沿用" }
            val turns = material.samples.map { VoiceStylePrompt.LessonTurn("我", it) }
            check(turns.isNotEmpty()) { "还没有可学习的本人文字，先在这个聊天里积累一些" }
            val request = VoiceStylePrompt.request(config, turns, material.prior, conversation = false)
            currentCoroutineContext().ensureActive()
            store.beforeRequest(ticket)
            val style = transport(config, request)
            currentCoroutineContext().ensureActive()
            store.save(ticket, style)
            style
        } finally { store.finish(job) }
    }
}
