package dev.jev.wechatmood.reply

import android.content.Context
import dev.jev.wechatmood.memory.LearningTrack
import dev.jev.wechatmood.memory.MemorySettings
import dev.jev.wechatmood.memory.MemoryStorage

/**
 * 模块内的「立即整理口吻」：把已采集到的本人文字交给 [VoiceStylePrompt]，
 * 结果写回 `MemoryStorage` 的 `ownStyle`（与自动整理共用同一字段，按联系人区分）。
 *
 * 只在设置页点击时执行；不读微信、不注册监听，失败只把异常抛给界面。
 */
internal object VoiceStyleStudy {
    private const val MAX_SAMPLES = 80

    /** 可学习的本人文字：已整理的范本 + 口吻队列里待整理的本人气泡。 */
    fun samples(ctx: Context, key: String): List<String> {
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
    suspend fun learn(ctx: Context, key: String): String {
        val config = MemorySettings.settings(ctx)
        check(config.isConfigured) { "请先在「回复 LLM」里保存地址、Key 和模型" }
        val turns = samples(ctx, key).map { VoiceStylePrompt.LessonTurn("我", it) }
        check(turns.isNotEmpty()) { "还没有可学习的本人文字，先在这个聊天里积累一些" }
        val prior = MemoryStorage.row(ctx, key)?.optString("ownStyle").orEmpty()
        val request = VoiceStylePrompt.request(config, turns, prior, conversation = false)
        val style = ReplyHttpClient().request(config, request) { body -> VoiceStylePrompt.parse(body) }
        MemoryStorage.updateStyle(ctx, key, style)
        return style
    }
}
