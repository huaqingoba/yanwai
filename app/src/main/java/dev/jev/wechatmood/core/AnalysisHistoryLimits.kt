package dev.jev.wechatmood.core

import java.util.Locale

data class AnalysisHistoryLimits(val maxMb: Long = 32L) {
    val normalized: AnalysisHistoryLimits get() = if (maxMb in 1L..RetentionSizes.MAX_MB) this
        else copy(maxMb = maxMb.coerceIn(1L, RetentionSizes.MAX_MB))
    val maxBytes: Long get() = maxMb.coerceIn(1L, RetentionSizes.MAX_MB) * RetentionSizes.BYTES_PER_MB
    val maxEntriesPerObject: Int = 20
    val maxRecords: Int get() = RetentionSizes.scaledCount(maxMb, 100L, 1000, 1_000_000)
    val maxObjects: Int get() = RetentionSizes.scaledCount(maxMb, 31L, 1000, 100_000)
    val short: String get() = String.format(Locale.US, "%s · %,d 条", RetentionSizes.readable(maxMb), maxRecords)
    val summary: String get() = String.format(Locale.US, "%s · 每对象 %d 次 · 最多 %,d 个对象",
        short, maxEntriesPerObject, maxObjects)

    companion object {
        val DEFAULT = AnalysisHistoryLimits()
        val PRESETS = RetentionSizes.PRESET_MB.map(::AnalysisHistoryLimits)

        fun fromMaxMb(maxMb: Long): AnalysisHistoryLimits {
            require(maxMb in 1L..RetentionSizes.MAX_MB) { "Invalid analysis history size" }
            return AnalysisHistoryLimits(maxMb)
        }

        fun read(read: (String) -> Any?) = AnalysisHistoryLimits(
            RetentionSizes.readMaxMb(read(ModulePrefs.KEY_ANALYSIS_HISTORY_MAX_MB)) ?: DEFAULT.maxMb)
    }
}
