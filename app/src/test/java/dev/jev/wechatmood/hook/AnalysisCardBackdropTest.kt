package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.GlassMaterial
import org.junit.Assert.*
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
        assertEquals(24, GlassMaterial.SAMPLE_BLEED_DP)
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

    @Test fun rootSnapshotIsRecordedOnceAndBlurredAfterTheMainThreadCapture() {
        val capture = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertTrue(capture.contains("fun snapshotAnalysisRoot(source: View, width: Int, height: Int,"))
        assertTrue(capture.contains("source.draw(canvas)"))
        assertTrue(capture.contains("Capture(bitmap, area, width, height, sigmaScreenPx, inputOwner = lease)"))
        val binding = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(binding.contains("GlassBackdrop.snapshotAnalysisRoot(root, size.width, size.height, captureBuffer)"))
        assertTrue(binding.contains("executor.execute"))
        assertTrue(binding.indexOf("executor.execute") < binding.indexOf("image.use { it.prepare() }"))
        assertTrue(binding.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(binding.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(binding.contains("state.begin(now) ?: return"))
        assertTrue(binding.contains("val current = state.complete(ticket)"))
        assertTrue(binding.contains("member.deliver(shared, root, it)"))
        assertFalse(binding.contains("GlassBackdrop.snapshot(root, card"))
        assertFalse(binding.contains("GlassBlur.pyramid"))
        assertFalse(binding.contains("gate.isIdle"))
    }

    @Test fun reusableRawRasterIsLeasedUntilWorkerPreparationAndPublishedFramesStayIndependent() {
        val capture = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        val root = capture.substringAfter("fun snapshotAnalysisRoot(").substringBefore("private fun snapshot(")
        assertTrue(root.contains("val lease = buffer.acquire(width, height)"))
        assertTrue(root.contains("inputOwner = lease"))
        assertTrue(root.contains("input?.close()"))
        assertFalse(root.contains("Bitmap.createBitmap"))
        assertTrue(capture.contains("if (inputOwner != null) inputOwner.close()"))
        val prepare = capture.substringAfter("fun prepare(bitmap:").substringBefore("fun capture(")
        assertTrue(prepare.contains("bitmap.getPixels(pixels"))
        assertTrue(prepare.contains("Bitmap.createBitmap(level.pixels"))
        val binding = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(binding.contains("!raster.bitmap.isRecycled && raster.bitmap.width == width && raster.bitmap.height == height"))
        assertTrue(binding.contains("image.use { it.prepare() }"))
    }

    @Test fun momentsCardsKeepTheirGradientPaletteAndUseMaterialOpacity() {
        assertEquals(AnalysisCardBackdrop.topColor(true, 80, true), AnalysisCardBackdrop.colors(true, 80, true).first)
        assertNotEquals(AnalysisCardBackdrop.topColor(true, 80, true),
            AnalysisCardBackdrop.momentsTopColor(true, 80, true))
        assertNotEquals(AnalysisCardBackdrop.bottomColor(true, 80, false),
            AnalysisCardBackdrop.momentsBottomColor(true, 80, false))
        assertTrue(AnalysisCardBackdrop.momentsStrokeColor(true) ushr 24 > 0x32)
        assertTrue(AnalysisCardBackdrop.momentsStrokeColor(false) ushr 24 > 0x32)
        assertFalse(AnalysisCardBackdrop.drawsBackdrop(true, 100))
        assertTrue(AnalysisCardBackdrop.drawsBackdrop(true, 80))
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        assertTrue(view.contains("if (momentsSurface) return"))
        assertTrue(view.contains("?.takeUnless { momentsSurface }"))
    }

    @Test fun missingSnapshotUsesStableOpaqueFallbackAndFailedFramesDoNotClearPublishedFrames() {
        assertEquals(255, AnalysisCardBackdrop.topColor(false, 20, true) ushr 24)
        assertEquals(255, AnalysisCardBackdrop.bottomColor(false, 80, false) ushr 24)
        assertEquals(0, AnalysisCardBackdrop.topColor(false, 0, true) ushr 24)
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        val accept = view.substringAfter("internal fun acceptSharedBackdrop(").substringBefore("internal fun acceptBackdrop(")
        assertTrue(accept.contains("val previous = snapshot"))
        assertTrue(accept.indexOf("snapshot = Snapshot") < accept.indexOf("previous?.release?.invoke()"))
        assertFalse(view.contains("visibility = View.INVISIBLE"))
    }
}
