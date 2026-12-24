package dev.jev.wechatmood.core

import java.util.Locale

data class AnalysisCacheLimits(val capacity: Int = 5000, val maxMb: Int = 32) {
    init { require(capacity in 1..100_000 && maxMb in 1..512) }
    val maxBytes: Long get() = maxMb * 1024L * 1024L
    val label: String get() = String.format(Locale.US, "%,d条 · %dMB", capacity, maxMb)
    val summary: String get() = String.format(Locale.US, "%,d 条 / %d MB", capacity, maxMb)

    companion object {
        val DEFAULT = AnalysisCacheLimits()
        val PRESETS = listOf(DEFAULT, AnalysisCacheLimits(10_000, 64), AnalysisCacheLimits(20_000, 128),
            AnalysisCacheLimits(50_000, 256), AnalysisCacheLimits(100_000, 512))

        fun read(read: (String) -> Any?) = AnalysisCacheLimits(
            (read(ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY) as? Int)?.takeIf { it in 1..100_000 } ?: DEFAULT.capacity,
            (read(ModulePrefs.KEY_ANALYSIS_CACHE_MAX_MB) as? Int)?.takeIf { it in 1..512 } ?: DEFAULT.maxMb)
    }
}
