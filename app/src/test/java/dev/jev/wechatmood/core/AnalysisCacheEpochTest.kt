package dev.jev.wechatmood.core

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AnalysisCacheEpochTest {
    @Test fun `at most one epoch IPC is made per two seconds including many memory hits`() {
        var now = 0L
        var reads = 0
        var invalidations = 0
        val epoch = AnalysisCacheEpoch({ now }, { reads++; 0L }, { invalidations++ })
        assertTrue(epoch.needsRefresh())
        repeat(100) { epoch.refresh() }
        assertEquals(1, reads)
        assertEquals(0, invalidations)
        now = 1999
        epoch.refresh()
        assertEquals(1, reads)
        now = 2000
        assertTrue(epoch.needsRefresh())
        epoch.refresh()
        assertEquals(2, reads)
        assertFalse(epoch.needsRefresh())
    }

    @Test fun `new epoch invalidates both content memory and restored card results only once`() {
        val memory = AnalysisCacheMemory()
        val key = AnalysisCacheKey("key")
        val result = CachedAnalysisResult(Mood("平静", 0.0, 0, ""), "{}")
        var now = 0L
        var remote = 0L
        var refreshes = 0
        val epoch = AnalysisCacheEpoch({ now }, { remote }, { memory.clear(); MoodStore.clear(); refreshes++ })
        MoodStore.clear()
        try {
            epoch.refresh()
            memory.save(key, result)
            assertTrue(MoodStore.restore("card", result))
            remote = 1L // Settings-page time/count cleanup increments the provider's persisted epoch.
            now = 1999L
            epoch.refresh()
            assertNotNull(memory.find(key))
            now = 2000L
            epoch.refresh()
            assertNull(memory.find(key))
            assertNull(MoodStore.get("card"))
            assertEquals(1, refreshes)
            assertEquals(1L, epoch.value)
            memory.save(key, result)
            now = 4000L
            epoch.refresh()
            assertNotNull(memory.find(key))
            assertEquals(1, refreshes)
        } finally { MoodStore.clear() }
    }

    @Test fun `failed epoch checks are throttled and recovery still detects cleanup`() {
        var now = 0L
        var reads = 0
        var available = false
        var invalidations = 0
        val epoch = AnalysisCacheEpoch({ now }, { reads++; check(available); 3L }, { invalidations++ })
        assertTrue(runCatching { epoch.refresh() }.isFailure)
        epoch.refresh()
        assertEquals(1, reads)
        assertEquals(0L, epoch.value)
        available = true
        now = 2000L
        epoch.refresh()
        assertEquals(2, reads)
        assertEquals(3L, epoch.value)
        assertEquals(1, invalidations)
    }

    @Test fun `bad responses never invalidate memory or adopt an invalid epoch`() {
        var now = 0L
        var remote = -1L
        var invalidations = 0
        val epoch = AnalysisCacheEpoch({ now }, { remote }, { invalidations++ })
        assertTrue(runCatching { epoch.refresh() }.isFailure)
        assertEquals(0, invalidations)
        remote = 5L
        now = 2000L
        epoch.refresh()
        assertEquals(1, invalidations)
        remote = 0L // Preference reset or epoch wrap also invalidates previously cached results.
        now = 4000L
        epoch.refresh()
        assertEquals(2, invalidations)
        assertEquals(0L, epoch.value)
    }

    @Test fun `overlapping workers serialize epoch reads and invalidate once`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        var reads = 0
        var invalidations = 0
        val epoch = AnalysisCacheEpoch({ 0L }, {
            reads++; started.countDown(); check(release.await(5, TimeUnit.SECONDS)); 1L
        }, { invalidations++ })
        try {
            val first = workers.submit { epoch.refresh() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val second = workers.submit { epoch.refresh() }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(1, reads)
            assertEquals(1, invalidations)
        } finally { release.countDown(); workers.shutdownNow() }
    }
}
