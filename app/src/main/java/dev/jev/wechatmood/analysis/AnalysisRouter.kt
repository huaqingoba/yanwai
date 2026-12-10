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
        shouldContinue: () -> Boolean = { true }, onEmotion: (Mood) -> Unit = {}): Mood {
        fun active() { if (!shouldContinue()) throw CancellationException("分析已停止或输入已改变") }
        active()
        check(settings.canAnalyze) { if (settings.emotion.source == EmotionSource.LLM) "请配置所选 LLM 模型" else "请配置 JEV API Key" }
        val llmEmotion = settings.emotion.source == EmotionSource.LLM
        var skippedImage = false
        suspend fun send(config: ReplySettings, payload: JSONObject): String {
            return try { exchangeLlm(config, payload) } catch (error: ReplyRequestFailure) {
                if (input.imageDataUri == null || error.kind != ReplyFailureKind.IMAGE_UNSUPPORTED) throw error
                active()
                skippedImage = true
                val textOnly = input.copy(imageDataUri = null)
                exchangeLlm(config, if (llmEmotion) LlmEmotionProtocol.payload(textOnly, config)
                    else IntentProtocol.payload(textOnly, config))
            }
        }
        val mood = if (llmEmotion) {
            val config = settings.emotionLlm
            val body = send(config, LlmEmotionProtocol.payload(input, config))
            active()
            LlmEmotionProtocol.parse(body)
        } else IntentAnalysis.analyze(input, settings.api, settings.intent, exchangeJev,
            { IntentProtocol.parse(send(settings.intent.llm, it)) }, shouldContinue, onEmotion)
        val note = when {
            input.imageKey == null -> return mood
            skippedImage || input.imageDataUri == null || (!llmEmotion && settings.intent.route == IntentRoute.JEV) ->
                "图像依据：当前模型仅收到文字上下文和「[图片]」。"
            !llmEmotion && !mood.intentFailed -> "图像依据：情绪概率仅参考文字，意图分析使用所附图片。"
            else -> return mood
        }
        return mood.copy(detail = mood.detail + "\n" + note)
    }
}
