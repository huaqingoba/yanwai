package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class AnalysisCacheLimitsTest {
    @Test fun defaultsMatchTheOriginalCacheCapacityAndByteBudget() {
        assertEquals(AnalysisCacheLimits(5000, 32L), AnalysisCacheLimits.read { null })
        assertEquals(32L * 1024 * 1024, AnalysisCacheLimits.DEFAULT.maxBytes)
    }

    @Test fun sixPresetsRoundtripBothPreferencesAndUseLongByteArithmetic() {
        assertEquals(listOf(5000, 10_000, 20_000, 50_000, 100_000, 200_000),
            AnalysisCacheLimits.PRESETS.map { it.capacity })
        assertEquals(listOf(32L, 64L, 128L, 256L, 512L, 1024L), AnalysisCacheLimits.PRESETS.map { it.maxMb })
        AnalysisCacheLimits.PRESETS.forEach { limits ->
            val prefs = mapOf(ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY to limits.capacity,
                ModulePrefs.KEY_ANALYSIS_CACHE_MAX_MB to limits.maxMb)
            assertEquals(limits, AnalysisCacheLimits.read(prefs::get))
            assertEquals(limits.maxMb * RetentionSizes.BYTES_PER_MB, limits.maxBytes)
        }
        assertEquals("100,000条 · 512MB", AnalysisCacheLimits.PRESETS[4].label)
        assertEquals("100,000 条 / 512 MB", AnalysisCacheLimits.PRESETS[4].summary)
        assertEquals("200,000条 · 1GB", AnalysisCacheLimits.PRESETS.last().label)
        assertEquals("200,000 条 / 1 GB", AnalysisCacheLimits.PRESETS.last().summary)
    }

    @Test fun customCapacityScalesWithoutOverflowAndPresetSizesKeepTheirExactCounts() {
        assertEquals(AnalysisCacheLimits(200_000, 1024), AnalysisCacheLimits.fromMaxMb(1024))
        assertEquals(AnalysisCacheLimits(409_600, 2048), AnalysisCacheLimits.fromMaxMb(2048))
        assertEquals(Int.MAX_VALUE - 1, AnalysisCacheLimits.fromMaxMb(RetentionSizes.MAX_MB).capacity)
        assertEquals(RetentionSizes.MAX_MB * RetentionSizes.BYTES_PER_MB,
            AnalysisCacheLimits.fromMaxMb(RetentionSizes.MAX_MB).maxBytes)
    }

    @Test fun legacyIntAndNewLongPreferencesAreReadAndMalformedFieldsFallBackIndependently() {
        assertEquals(AnalysisCacheLimits(10_000, 64), AnalysisCacheLimits.read {
            if (it == ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY) 10_000 else 64
        })
        assertEquals(AnalysisCacheLimits(10_000, 64), AnalysisCacheLimits.read {
            if (it == ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY) 10_000 else 64L
        })
        for (invalid in listOf(null, "5000", -1, 0)) {
            assertEquals(AnalysisCacheLimits.DEFAULT, AnalysisCacheLimits.read { invalid })
        }
        assertEquals(AnalysisCacheLimits(10_000, 32), AnalysisCacheLimits.read {
            if (it == ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY) 10_000 else -1L
        })
        assertEquals(AnalysisCacheLimits(5000, 64), AnalysisCacheLimits.read {
            if (it == ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY) Int.MAX_VALUE else 64
        })
        assertEquals(AnalysisCacheLimits.DEFAULT, AnalysisCacheLimits.read {
            if (it == ModulePrefs.KEY_ANALYSIS_CACHE_MAX_MB) RetentionSizes.MAX_MB + 1 else 5000
        })
    }

    @Test fun callerNamespaceRejectsAbsentMalformedAndRawConversationIdentifiers() {
        listOf("", "synthetic", "A".repeat(64), "a".repeat(63), "a".repeat(65), "../private").forEach {
            assertTrue(runCatching { AnalysisCacheKey.forCaller(1, it) }.exceptionOrNull() is IllegalArgumentException)
        }
        val hash = AnalysisCacheKey.digest("synthetic-account", "synthetic-contact")
        assertEquals(AnalysisCacheKey.digest("1", hash), AnalysisCacheKey.forCaller(1, hash))
        assertNotEquals(AnalysisCacheKey.forCaller(1, hash), AnalysisCacheKey.forCaller(2, hash))
    }
}
