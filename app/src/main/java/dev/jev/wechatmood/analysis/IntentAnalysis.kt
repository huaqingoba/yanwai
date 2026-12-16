package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.IntentSettings
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** One analysis-model request returns both the emotion distribution and the three reading fields. */
object IntentAnalysis {
    suspend fun analyze(input: AnalysisInput, intent: IntentSettings,
        exchangeLlm: suspend (ReplySettings, JSONObject) -> String,
        shouldContinue: () -> Boolean = { true }, onEmotion: (Mood) -> Unit = {}): Mood {
        fun checkActive() { if (!shouldContinue()) throw CancellationException("分析已停止") }
        checkActive()
        if (!intent.llm.isConfigured) throw IllegalStateException("分析模型尚未配置")
        val mood = LlmEmotionProtocol.parse(exchangeLlm(intent.llm, LlmEmotionProtocol.payload(input, intent.llm)))
        checkActive()
        onEmotion(mood)
        return mood
    }
}
