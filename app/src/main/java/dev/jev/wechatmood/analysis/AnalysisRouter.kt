package dev.jev.wechatmood.analysis

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.AnalysisMedia
import dev.jev.wechatmood.core.Mood
import dev.jev.wechatmood.core.RuntimeSettings
import dev.jev.wechatmood.reply.ReplyFailureKind
import dev.jev.wechatmood.reply.ReplyRequestFailure
import dev.jev.wechatmood.reply.ReplySettings
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Emotion, intent, concern and tone all come from the configured analysis model. */
object AnalysisRouter {
    suspend fun analyze(input: AnalysisInput, settings: RuntimeSettings,
        exchangeLlm: suspend (ReplySettings, JSONObject) -> String,
        shouldContinue: () -> Boolean = { true }, onEmotion: (Mood) -> Unit = {},
        mediaEnabled: () -> Boolean = { true },
        imageEnabled: () -> Boolean = { settings.analysisImageEnabled },
        emojiEnabled: () -> Boolean = { settings.analysisEmojiEnabled }): Mood {
        fun active() { if (!shouldContinue()) throw CancellationException("分析已停止或输入已改变") }
        active()
        check(settings.canAnalyze) { "请先配置分析模型" }
        val config = settings.intent.llm
        val containsImage = input.imageKey != null
        var mediaDisabled = false
        fun requestInput(): AnalysisInput {
            val imageAllowed = settings.analysisImageEnabled && imageEnabled() && mediaEnabled()
            val emojiAllowed = settings.analysisEmojiEnabled && emojiEnabled()
            val enabled = AnalysisMedia.visualEnabled(input, imageAllowed, emojiAllowed)
            if (!enabled && input.imageAccompaniesText && containsImage) mediaDisabled = true
            if (!enabled && containsImage) mediaDisabled = true
            return AnalysisMedia.requestInput(input, imageAllowed, emojiAllowed)
        }
        val target = requestInput()
        var sentInput = target
        var skippedImage = false
        val exchange: suspend (ReplySettings, JSONObject) -> String = exchange@{ _, _ ->
            active()
            val current = requestInput()
            sentInput = current
            try { exchangeLlm(config, LlmEmotionProtocol.payload(current, config)) }
            catch (error: ReplyRequestFailure) {
                if (current.selectedImageDataUris.isEmpty() || error.kind != ReplyFailureKind.IMAGE_UNSUPPORTED) throw error
                active()
                skippedImage = true
                val textOnly = requestInput().copy(imageDataUri = null, imageDataUris = emptyList(), imageUnavailable = true)
                sentInput = textOnly
                exchangeLlm(config, LlmEmotionProtocol.payload(textOnly, config))
            }
        }
        val mood = IntentAnalysis.analyze(target, settings.intent, exchange, { shouldContinue() })
        active()
        onEmotion(mood)
        val imageNote = when {
            !containsImage -> ""
            input.imageUnavailable && input.analysisScope.startsWith("仅") -> "\n所选图片未能读取；因未选择文字，不会猜测图片内容。"
            input.imageUnavailable && input.imageAccompaniesText && sentInput.selectedImageDataUris.isEmpty() -> "\n图片未能读取，已改用纯文字分析。"
            input.imageUnavailable && input.imageAccompaniesText -> "\n部分配图未能读取，已结合可读取的图片和文字分析。"
            skippedImage && input.analysisScope.startsWith("仅") -> "\n模型不支持图片，无法分析所选图像。"
            skippedImage -> "\n模型不支持图片，已改用纯文字分析。"
            mediaDisabled && input.imageIsEmoji -> "\n表情分析已关闭，保留可读的表情文字。"
            mediaDisabled && input.imageAccompaniesText -> "\n图片分析已关闭，仅分析文字。"
            mediaDisabled -> "\n图片分析已关闭；该图片仅有占位文字，未据此猜测内容。"
            sentInput.imageDataUri == null && sentInput.imageAccompaniesText -> "\n图片未能读取，已改用纯文字分析。"
            sentInput.imageDataUri == null -> "\n图像依据：当前请求只包含文字上下文和「[图片]」。"
            else -> ""
        }
        return mood.copy(detail = mood.detail + imageNote)
    }
}
