package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.AnalysisInput
import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.core.Mood

/** Export the visible analysis only; never copy raw messages, contact profiles or model payloads. */
internal object ChatAnalysisPresentation {
    fun scope(input: AnalysisInput): String = if (input.talker.endsWith("@chatroom")) "群聊" else "单聊"

    @Suppress("UNUSED_PARAMETER") // Input is optional for the shared copy/share/history API; evidence stays private.
    fun resultText(mood: Mood?, input: AnalysisInput? = null): String = buildList {
        add("聊天分析")
        if (mood == null) {
            add("暂无分析结果")
        } else if (mood.intentFailed) {
            add("分析结果暂不可用，请重新分析。")
        } else {
            val emotions = EmotionIndicator.from(mood.distribution)
            add("情绪：${emotions.joinToString("、") { "${it.label} ${it.percent}" }}")
            AnalysisCardContent.lines(mood, CardDisplaySettings()).asSequence()
                .filterNot { it.emotion || it.label == "智能分析" }
                .map { it.text.trim() }.filter(String::isNotBlank).forEach(::add)
        }
    }.joinToString("\n")

    fun shareText(mood: Mood?, input: AnalysisInput? = null): String = resultText(mood, input).take(8000)
}
