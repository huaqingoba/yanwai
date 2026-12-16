package dev.jev.wechatmood.memory

import dev.jev.wechatmood.reply.ReplyHttpClient
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.VoiceStylePrompt

/** A synthetic style request: no storage, chat reads, task queues or reply-session cache. */
internal object MemoryModelProbe {
    internal fun payload(settings: ReplySettings) = VoiceStylePrompt.request(settings,
        listOf(VoiceStylePrompt.LessonTurn("我", "好呀，周末公园见。"),
            VoiceStylePrompt.LessonTurn("我", "行，那就这么定啦。")), "", conversation = false)

    suspend fun test(settings: ReplySettings, http: ReplyHttpClient = ReplyHttpClient(
        recordUsage = { _, _ -> }, sessionCache = null)): String =
        http.request(settings, payload(settings), singleAttempt = true, parse = VoiceStylePrompt::parse)
}
