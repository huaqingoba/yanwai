package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class AnalysisCacheLimitsTest {
    @Test fun `defaults match old capacity and byte budget`() {
        assertEquals(AnalysisCacheLimits(5000, 32), AnalysisCacheLimits.read { null })
        assertEquals(32L * 1024 * 1024, AnalysisCacheLimits.DEFAULT.maxBytes)
    }

    @Test fun `five presets roundtrip both preferences and use long byte arithmetic`() {
        assertEquals(listOf(5000, 10_000, 20_000, 50_000, 100_000), AnalysisCacheLimits.PRESETS.map { it.capacity })
        assertEquals(listOf(32, 64, 128, 256, 512), AnalysisCacheLimits.PRESETS.map { it.maxMb })
        AnalysisCacheLimits.PRESETS.forEach { limits ->
            val prefs = mapOf(ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY to limits.capacity, ModulePrefs.KEY_ANALYSIS_CACHE_MAX_MB to limits.maxMb)
            assertEquals(limits, AnalysisCacheLimits.read(prefs::get))
            assertEquals(limits.maxMb * 1024L * 1024, limits.maxBytes)
        }
        assertEquals("100,000条 · 512MB", AnalysisCacheLimits.PRESETS.last().label)
        assertEquals("100,000 条 / 512 MB", AnalysisCacheLimits.PRESETS.last().summary)
    }

    @Test fun `malformed and unbounded preferences fall back independently`() {
        for (invalid in listOf(null, "5000", 5000L, -1, 0, Int.MAX_VALUE)) {
            assertEquals(AnalysisCacheLimits.DEFAULT, AnalysisCacheLimits.read { invalid })
        }
        assertEquals(AnalysisCacheLimits(10_000, 32), AnalysisCacheLimits.read {
            if (it == ModulePrefs.KEY_ANALYSIS_CACHE_CAPACITY) 10_000 else -1
        })
    }

    @Test fun `caller namespace rejects absent malformed and raw conversation identifiers`() {
        listOf("", "alice", "A".repeat(64), "a".repeat(63), "a".repeat(65), "../private").forEach {
            assertTrue(runCatching { AnalysisCacheKey.forCaller(1, it) }.exceptionOrNull() is IllegalArgumentException)
        }
        val hash = AnalysisCacheKey.digest("account", "alice")
        assertEquals(AnalysisCacheKey.digest("1", hash), AnalysisCacheKey.forCaller(1, hash))
        assertNotEquals(AnalysisCacheKey.forCaller(1, hash), AnalysisCacheKey.forCaller(2, hash))
    }
}
