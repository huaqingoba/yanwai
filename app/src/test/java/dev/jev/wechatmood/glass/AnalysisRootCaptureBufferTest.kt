package dev.jev.wechatmood.glass

import org.junit.Assert.*
import org.junit.Test

/** Ownership tests use plain rasters: no Android Bitmap/native runtime is needed on the JVM. */
class AnalysisRootCaptureBufferTest {
    private class Raster(val width: Int, val height: Int) { var disposed = false }
    private class Fixture {
        val created = mutableListOf<Raster>()
        val disposed = mutableListOf<Raster>()
        val buffer = AnalysisRootCaptureBuffer(
            create = { width, height -> Raster(width, height).also(created::add) },
            matches = { raster, width, height -> raster.width == width && raster.height == height },
            dispose = { raster ->
                check(!raster.disposed) { "a raster was disposed twice" }
                raster.disposed = true
                disposed += raster
            },
        )
    }

    @Test fun sameSizeCapturesReuseOneUnpublishedRasterWithoutAllocatingAgain() {
        val f = Fixture()
        val first = f.buffer.acquire(164, 360)
        val raster = first.value
        first.close()
        repeat(30) {
            f.buffer.acquire(164, 360).use { assertSame(raster, it.value) }
        }
        assertEquals(1, f.created.size)
        assertTrue(f.disposed.isEmpty())
        f.buffer.clear()
        assertEquals(listOf(raster), f.disposed)
    }

    @Test fun aBusyRasterIsNeverHandedOutToAnotherCapture() {
        val f = Fixture()
        val first = f.buffer.acquire(164, 360)
        val second = f.buffer.acquire(164, 360)
        assertNotSame(first.value, second.value)
        first.close()
        second.close()
        assertEquals(listOf(second.value), f.disposed) // Only one cached slot is retained.
        f.buffer.clear()
        assertTrue(first.value.disposed)
    }

    @Test fun sizeChangeDisposesThePreviousRasterAndCreatesTheExactRequestedSize() {
        val f = Fixture()
        val old = f.buffer.acquire(164, 360)
        old.close()
        f.buffer.acquire(360, 203).use {
            assertEquals(360, it.value.width)
            assertEquals(203, it.value.height)
            assertNotSame(old.value, it.value)
            assertTrue(old.value.disposed)
        }
        assertEquals(2, f.created.size)
        f.buffer.clear()
    }

    @Test fun trimDuringBlurDefersDisposalUntilTheWorkerReleasesItsInput() {
        val f = Fixture()
        val busy = f.buffer.acquire(164, 360)
        f.buffer.clear()
        assertFalse("trim must not recycle a worker's live input", busy.value.disposed)
        busy.close()
        assertTrue(busy.value.disposed)
        f.buffer.acquire(164, 360).use { assertNotSame(busy.value, it.value) }
        f.buffer.clear()
    }

    @Test fun latePreTrimLeaseCannotReplaceOrEvictTheNewGenerationsRaster() {
        val f = Fixture()
        val old = f.buffer.acquire(164, 360)
        f.buffer.clear()
        val current = f.buffer.acquire(164, 360)
        current.close()
        old.close()
        assertTrue(old.value.disposed)
        assertFalse(current.value.disposed)
        f.buffer.acquire(164, 360).use { assertSame(current.value, it.value) }
        f.buffer.clear()
    }

    @Test fun leaseCloseAndRepeatedTrimAreIdempotent() {
        val f = Fixture()
        val input = f.buffer.acquire(164, 360)
        input.close()
        input.close()
        f.buffer.clear()
        f.buffer.clear()
        input.close()
        assertEquals(listOf(input.value), f.disposed)
    }

    @Test fun failedPreparationStillReturnsTheUnpublishedInputForReuse() {
        val f = Fixture()
        val input = f.buffer.acquire(164, 360)
        assertThrows(IllegalStateException::class.java) {
            input.use { error("filter failed") }
        }
        f.buffer.acquire(164, 360).use { assertSame(input.value, it.value) }
        assertEquals(1, f.created.size)
        f.buffer.clear()
    }
}
