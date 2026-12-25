package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class AnalysisHistoryLimitsTest {
    @Test fun defaultsAndEveryPresetUseTheSharedSizeLadderAndExpectedBudgets() {
        assertEquals(AnalysisHistoryLimits(32), AnalysisHistoryLimits.read { null })
        assertEquals(listOf(32L, 64L, 128L, 256L, 512L, 1024L), AnalysisHistoryLimits.PRESETS.map { it.maxMb })
        val default = AnalysisHistoryLimits.DEFAULT
        assertEquals(20, default.maxEntriesPerObject)
        assertEquals(3200, default.maxRecords)
        assertEquals(1000, default.maxObjects)
        assertEquals(32L * 1024 * 1024, default.maxBytes)
        assertEquals("32 MB · 3,200 条 · 每对象 20 次 · 最多 1,000 个对象", default.summary)
        val oneGb = AnalysisHistoryLimits.fromMaxMb(1024)
        assertEquals(102_400, oneGb.maxRecords)
        assertEquals(31_744, oneGb.maxObjects)
        assertEquals("1 GB · 102,400 条", oneGb.short)
    }

    @Test fun customCountsScaleThenClampAndByteArithmeticStaysSafe() {
        assertEquals(AnalysisHistoryLimits(2048), AnalysisHistoryLimits.fromMaxMb(2048))
        assertEquals(204_800, AnalysisHistoryLimits(2048).maxRecords)
        assertEquals(63_488, AnalysisHistoryLimits(2048).maxObjects)
        val huge = AnalysisHistoryLimits(RetentionSizes.MAX_MB)
        assertEquals(1_000_000, huge.maxRecords)
        assertEquals(100_000, huge.maxObjects)
        assertEquals(Long.MAX_VALUE / RetentionSizes.BYTES_PER_MB * RetentionSizes.BYTES_PER_MB, huge.maxBytes)
        assertEquals(AnalysisHistoryLimits(RetentionSizes.MAX_MB), AnalysisHistoryLimits(Long.MAX_VALUE).normalized)
    }

    @Test fun preferencesAcceptOldIntAndNewLongAndFallBackOnBadOrUnsafeValues() {
        assertEquals(AnalysisHistoryLimits(64), AnalysisHistoryLimits.read { 64 })
        assertEquals(AnalysisHistoryLimits(64), AnalysisHistoryLimits.read { 64L })
        for (invalid in listOf(null, "64", 0, -1, RetentionSizes.MAX_MB + 1))
            assertEquals(invalid.toString(), AnalysisHistoryLimits.DEFAULT, AnalysisHistoryLimits.read { invalid })
    }
}
