package dev.jev.wechatmood.core

import java.util.Locale

data class AnalysisCacheLimits(val capacity: Int = 5000, val maxMb: Long = 32L) {
    init { require(capacity in 1 until Int.MAX_VALUE && maxMb >= 1L) }
    val maxBytes: Long get() = maxMb.coerceAtMost(RetentionSizes.MAX_MB) * RetentionSizes.BYTES_PER_MB
    val label: String get() = String.format(Locale.US, "%,d条 · %s", capacity, RetentionSizes.label(maxMb))
    val summary: String get() = String.format(Locale.US, "%,d 条 / %s", capacity, RetentionSizes.readable(maxMb))

    companion object {
        val PRESETS = listOf(AnalysisCacheLimits(5000, 32L), AnalysisCacheLimits(10_000, 64L),
            AnalysisCacheLimits(20_000, 128L), AnalysisCacheLimits(50_000, 256L),
            AnalysisCacheLimits(100_000, 512L), AnalysisCacheLimits(200_000, 1024L))
        val DEFAULT = PRESETS.first()

        fun fromMaxMb(maxMb: Long): AnalysisCacheLimits {
            require(maxMb in 1L..RetentionSizes.MAX_MB) { "Invalid analysis cache size" }
            return PRESETS.firstOrNull { it.maxMb == maxMb } ?: AnalysisCacheLimits(
                RetentionSizes.scaledCount(maxMb, 200L, 5000, Int.MAX_VALUE - 1), maxMb)
        }

        fun read(read: (String) -> Any?) = AnalysisCacheLimits(
            RetentionSizes.wholeNumber(read(ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY))
                ?.takeIf { it in 1L until Int.MAX_VALUE.toLong() }?.toInt() ?: DEFAULT.capacity,
            RetentionSizes.readMaxMb(read(ModulePrefs.KEY_ANALYSIS_CACHE_MAX_MB)) ?: DEFAULT.maxMb)
    }
}
