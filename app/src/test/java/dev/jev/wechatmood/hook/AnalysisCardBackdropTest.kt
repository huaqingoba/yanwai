package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AnalysisCardBackdropTest {
    @Test fun sharedRootRasterIsCappedAtSevenHundredTwentyPixelsWithoutUpscaling() {
        assertEquals(AnalysisCardBackdrop.PixelSize(328, 720), AnalysisCardBackdrop.captureSize(1440, 3168))
        assertEquals(AnalysisCardBackdrop.PixelSize(720, 405), AnalysisCardBackdrop.captureSize(1920, 1080))
        assertEquals(AnalysisCardBackdrop.PixelSize(320, 180), AnalysisCardBackdrop.captureSize(320, 180))
        assertNull(AnalysisCardBackdrop.captureSize(0, 180))
        assertNull(AnalysisCardBackdrop.captureSize(320, 0))
        assertEquals(720, AnalysisCardBackdrop.MAX_CAPTURE_EDGE)
        assertEquals(100L, AnalysisCardBackdrop.CAPTURE_THROTTLE_MS)
        assertEquals(140L, AnalysisCardBackdrop.SCROLL_SETTLE_MS)
    }

    @Test fun savedBackdropMappingFollowsCardMotionWithoutChangingItsScale() {
        val mapping = requireNotNull(AnalysisCardBackdrop.mapping(400, 320, -100f, -200f, 1_000f, 800f))
        val moved = AnalysisCardBackdrop.followOffset(mapping, -18f, 24f)
        assertEquals(mapping.scaleX, moved.scaleX, 0f)
        assertEquals(mapping.scaleY, moved.scaleY, 0f)
        assertEquals(-82f, moved.translateX, 0f)
        assertEquals(-224f, moved.translateY, 0f)
    }

    @Test fun cropCoordinatesMapOneSharedRootTextureIntoEachCardsLocalCanvas() {
        val area = requireNotNull(AnalysisCardBackdrop.cardArea(1_000, 800, 100, 200, 300, 180))
        assertEquals(-100f, area.left, 0f)
        assertEquals(-200f, area.top, 0f)
        assertEquals(900f, area.right, 0f)
        assertEquals(600f, area.bottom, 0f)
        val mapping = requireNotNull(AnalysisCardBackdrop.mapping(400, 320,
            area.left, area.top, area.right - area.left, area.bottom - area.top))
        assertEquals(2.5f, mapping.scaleX, 0f)
        assertEquals(2.5f, mapping.scaleY, 0f)
        assertEquals(-100f, mapping.translateX, 0f)
        assertNull(AnalysisCardBackdrop.cardArea(1_000, 800, 1_100, 0, 100, 100))
        assertNull(AnalysisCardBackdrop.mapping(0, 320, 0f, 0f, 100f, 100f))
    }

    @Test fun rootSnapshotIsCapturedOnceThenBlurredOffTheMainThread() {
        val binding = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(binding.contains("private fun snapshotAnalysisRoot(source: View, width: Int, height: Int,"))
        assertTrue(binding.contains("FrostedAnalysisView.withCaptureExcluded { source.draw(lease.value.canvas) }"))
        assertTrue(binding.contains("val radius = PanelBlur.radius(sigmaScreenPx, scale)"))
        assertTrue(binding.contains("PanelBlur.boxBlur(pixels, bitmap.width, bitmap.height, radius)"))
        assertTrue(binding.contains("snapshotAnalysisRoot(root, size.width, size.height, captureBuffer)"))
        assertTrue(binding.indexOf("executor.execute") < binding.indexOf("image.use { it.prepare(sigma) }"))
        assertTrue(binding.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(binding.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(binding.contains("state.begin(now) ?: return"))
        assertTrue(binding.contains("val current = state.complete(ticket)"))
        assertTrue(binding.contains("member.deliver(shared, root, it)"))
        assertTrue(binding.contains("if (ModulePrefs.panelStyle.blur == 0)"))
        assertFalse(binding.contains("PixelCopy"))
        assertFalse(binding.contains("RenderNode"))
    }

    @Test fun reusableCaptureRasterIsLeasedUntilPreparationAndInvalidatedSafely() {
        var created = 0
        var disposed = 0
        val buffer = AnalysisRootCaptureBuffer(
            create = { width, height -> created++; "$width:$height:$created" },
            matches = { value, width, height -> value.startsWith("$width:$height:") },
            dispose = { disposed++ },
        )
        val first = buffer.acquire(20, 10)
        val firstValue = first.value
        first.close()
        val reused = buffer.acquire(20, 10)
        assertSame(firstValue, reused.value)
        reused.close()
        val stale = buffer.acquire(20, 10)
        buffer.clear()
        stale.close()
        assertEquals(1, disposed)
        assertNotSame(firstValue, buffer.acquire(20, 10).value)
        assertEquals(2, created)
    }

    @Test fun everyChatAndMomentsTintUsesTheFullAlphaRangeWithOrWithoutASnapshot() {
        for (dark in listOf(false, true)) for (hasSnapshot in listOf(false, true))
            for (transparency in 0..100) {
                val expectedAlpha = ((100 - transparency) * 255 + 50) / 100
                val colors = listOf(
                    AnalysisCardBackdrop.topColor(hasSnapshot, transparency, dark),
                    AnalysisCardBackdrop.bottomColor(hasSnapshot, transparency, dark),
                    AnalysisCardBackdrop.momentsTopColor(hasSnapshot, transparency, dark),
                    AnalysisCardBackdrop.momentsBottomColor(hasSnapshot, transparency, dark),
                )
                colors.forEach { assertEquals(expectedAlpha, it ushr 24) }
            }
    }

    @Test fun bothAnalysisCardSurfacesKeepTheirPaletteAndAlwaysHonorTransparency() {
        assertEquals(204, AnalysisCardBackdrop.topColor(false, 20, true) ushr 24)
        assertEquals(204, AnalysisCardBackdrop.topColor(true, 20, true) ushr 24)
        assertEquals(0, AnalysisCardBackdrop.bottomColor(false, 100, false) ushr 24)
        assertEquals(255, AnalysisCardBackdrop.topColor(true, 0, true) ushr 24)
        assertNotSame(AnalysisCardBackdrop.topColor(true, 20, true),
            AnalysisCardBackdrop.momentsTopColor(true, 20, true))
        assertNotSame(AnalysisCardBackdrop.bottomColor(true, 20, false),
            AnalysisCardBackdrop.momentsBottomColor(true, 20, false))
        assertTrue(AnalysisCardBackdrop.momentsStrokeColor(true) ushr 24 > 0x32)
        assertTrue(AnalysisCardBackdrop.momentsStrokeColor(false) ushr 24 > 0x32)
        assertFalse(AnalysisCardBackdrop.drawsBackdrop(false, 30))
        assertFalse(AnalysisCardBackdrop.drawsBackdrop(true, 0))
        assertTrue(AnalysisCardBackdrop.drawsBackdrop(true, 80))
        assertEquals(AnalysisCardBackdrop.topColor(true, 20, true), AnalysisCardBackdrop.colors(false, 20, true).first)
    }
}
