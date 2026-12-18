package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardDisplaySettings
import dev.jev.wechatmood.core.EmotionIndicator
import dev.jev.wechatmood.core.Mood

/** Card-only presentation helpers. No profile/archive text is accepted by these methods. */
internal object MomentsAnalysisPresentation {
    fun content(mood: Mood, display: CardDisplaySettings, expanded: Boolean, imageStatus: String,
        loading: Boolean = false): AnalysisCardMotion.Content {
        val complete = AnalysisCardContent.lines(mood, display, loading)
        val emotion = complete.firstOrNull { it.emotion } ?: AnalysisCardContent.Line("", emotion = true)
        val title = AnalysisCardContent.Line("朋友圈分析", label = "朋友圈分析")
        val status = imageStatus.takeIf(String::isNotBlank)?.let { AnalysisCardContent.Line(it) }
        val intent = complete.firstOrNull { it.label == "意图解析：" }
            ?: AnalysisCardContent.Line("意图解析：信息不足，无法判断意图。", label = "意图解析：")
        val lines = if (loading) buildList {
            add(emotion); add(title); status?.let(::add)
            complete.drop(1).filterNot { it.label == "智能分析" }.forEach(::add)
        } else if (expanded) buildList {
            add(emotion); add(title); status?.let(::add)
            complete.drop(1).filterNot { it.label == "智能分析" }.forEach(::add)
        } else buildList {
            add(emotion); add(title); status?.let(::add); add(intent)
            complete.firstOrNull { it.text.contains("分析失败") || it.text.contains("返回不完整") }?.let(::add)
        }
        val emotions = EmotionIndicator.from(mood.distribution)
            .sortedBy { EmotionIndicator.colors.keys.indexOf(it.label) }
        return AnalysisCardMotion.Content(lines, emotions, loading)
    }

    fun resultText(mood: Mood, scope: String, imageStatus: String): String = buildList {
        add("朋友圈分析 · $scope")
        val emotions = EmotionIndicator.from(mood.distribution)
        add("情绪：${emotions.joinToString("、") { "${it.label} ${it.percent}%" }}")
        imageStatus.takeIf(String::isNotBlank)?.let(::add)
        AnalysisCardContent.lines(mood, CardDisplaySettings()).asSequence()
            .filterNot { it.emotion || it.label == "智能分析" || it.label == "朋友圈分析" }
            .map { it.text.trim() }.filter(String::isNotBlank).forEach(::add)
    }.joinToString("\n").trim()

    fun shareText(mood: Mood, scope: String, imageStatus: String): String =
        resultText(mood, scope, imageStatus).take(8000)
}

internal object MomentsGlassBarMotion {
    const val DURATION_MS = 180L
    fun heightAt(start: Int, end: Int, fraction: Float): Int =
        (start + (end - start) * fraction.coerceIn(0f, 1f)).toInt()
}

internal object MomentsFirstCardTip {
    fun claim(alreadyShown: Boolean, persist: () -> Boolean): Boolean =
        !alreadyShown && runCatching(persist).getOrDefault(false)
}
