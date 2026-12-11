package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.*
import dev.jev.wechatmood.reply.ReplySettings
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import org.json.JSONObject
import kotlinx.coroutines.CancellationException

/** Every entry uses the configured models. Only an explicit image capability rejection retries as text. */
object AnalysisRouter {
    suspend fun analyze(input: AnalysisInput, settings: RuntimeSettings,
        exchangeJev: suspend (JSONObject) -> String, exchangeLlm: suspend (ReplySettings, JSONObject) -> String,
        shouldContinue: () -> Boolean = { true }, onEmotion: (Mood) -> Unit = {},
        mediaEnabled: () -> Boolean = { settings.analysisMediaEnabled }): Mood {
        fun active() { if (!shouldContinue()) throw CancellationException("分析已停止或输入已改变") }
        active()
        fun requestInput() = AnalysisMedia.requestInput(input, settings.analysisMediaEnabled && mediaEnabled())
        val target = requestInput()
        check(settings.canAnalyze) { if (settings.emotion.source == EmotionSource.LLM) "请配置所选 LLM 模型" else "请配置 JEV API Key" }
        val llmEmotion = settings.emotion.source == EmotionSource.LLM
        var skippedImage = false
        var sentInput = target
        suspend fun send(config: ReplySettings, payload: JSONObject): String {
            active()
            val current = requestInput()
            val request = if (current == target) payload else if (llmEmotion) LlmEmotionProtocol.payload(current, config)
                else IntentProtocol.payload(current, config)
            sentInput = current
            return try { exchangeLlm(config, request) } catch (error: ReplyRequestFailure) {
                if (current.imageDataUri == null || error.kind != ReplyFailureKind.IMAGE_UNSUPPORTED) throw error
                active()
                skippedImage = true
                val textOnly = requestInput().copy(imageDataUri = null)
                exchangeLlm(config, if (llmEmotion) LlmEmotionProtocol.payload(textOnly, config)
                    else IntentProtocol.payload(textOnly, config))
            }
        }
        val mood = if (llmEmotion) {
            val config = settings.emotionLlm
            val body = send(config, LlmEmotionProtocol.payload(target, config))
            active()
            LlmEmotionProtocol.parse(body)
        } else IntentAnalysis.analyze(target, settings.api, settings.intent, { payload ->
            active()
            requestInput() // Reject a newly disabled image before even the text-only JEV stage.
            exchangeJev(payload)
        },
            { IntentProtocol.parse(send(settings.intent.llm, it)) }, shouldContinue, onEmotion)
        val note = when {
            sentInput.imageKey == null -> return mood
            skippedImage || sentInput.imageDataUri == null || (!llmEmotion && settings.intent.route == IntentRoute.JEV) ->
                "图像依据：当前模型仅收到文字上下文和「[图片]」。"
            !llmEmotion && !mood.intentFailed -> "图像依据：情绪概率仅参考文字，意图分析使用所附图片。"
            else -> return mood
        }
        return mood.copy(detail = mood.detail + "\n" + note)
    }
}
