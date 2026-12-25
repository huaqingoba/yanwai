package dev.jev.wechatmood.core

import java.util.Locale

/** Both settings surfaces use these exact choices, labels, selection and custom-input copy. */
class RetentionPickerOptions(val kind: Kind, currentMaxMb: Long) {
    enum class Kind(val title: String, val customTitle: String) {
        CACHE("分析缓存容量上限", "自定义缓存容量（GB）"),
        HISTORY("分析历史保留容量", "自定义历史保留容量（GB）"),
    }

    val labels: List<String> = RetentionSizes.PRESET_MB.map { maxMb ->
        when (kind) {
            Kind.CACHE -> String.format(Locale.US, "%,d 条 · %s",
                AnalysisCacheLimits.fromMaxMb(maxMb).capacity, RetentionSizes.label(maxMb))
            Kind.HISTORY -> AnalysisHistoryLimits.fromMaxMb(maxMb).short
        }
    } + CUSTOM_LABEL
    val selectedIndex: Int = RetentionSizes.PRESET_MB.indexOf(currentMaxMb)
        .takeIf { it >= 0 } ?: RetentionSizes.PRESET_MB.size

    fun maxMbAt(index: Int): Long? = RetentionSizes.PRESET_MB.getOrNull(index)

    companion object {
        const val CUSTOM_LABEL = "自定义（GB）…"
        const val INPUT_HINT = "单位 GB，例如 1.5（无上限）"
        const val INPUT_DESCRIPTION = "输入正数，单位 GB，可小数，不设上限；按 1 GB = 1024 MB 换算。"
        const val INPUT_ERROR = "请输入大于 0 的数字（单位 GB）"
    }
}
