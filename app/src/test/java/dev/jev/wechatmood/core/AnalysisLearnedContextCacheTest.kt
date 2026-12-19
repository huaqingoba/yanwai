package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test

class AnalysisLearnedContextCacheTest {
    @Test fun contextLoadsOffScanThenRefreshesAndExpires() {
        val queued = ArrayDeque<() -> Unit>()
        var now = 100L
        var refreshed = 0
        val cache = AnalysisLearnedContextCache({ queued.addLast(it) }, { refreshed++ }, { now }, ttlNanos = 10)
        val loaded = AnalysisLearnedContextCache.Value("profile", "style")
        assertNull(cache.getOrLoad("input", { loaded }))
        assertEquals(1, queued.size)
        queued.removeFirst().invoke()
        assertEquals(1, refreshed)
        assertEquals(loaded, cache.getOrLoad("input") { fail("must use cached value"); loaded })
        now += 11
        assertNull(cache.getOrLoad("input", { AnalysisLearnedContextCache.Value("new") }))
        queued.removeFirst().invoke()
        assertEquals(AnalysisLearnedContextCache.Value("new"), cache.getOrLoad("input") { fail("must use refreshed value"); loaded })
    }
}
