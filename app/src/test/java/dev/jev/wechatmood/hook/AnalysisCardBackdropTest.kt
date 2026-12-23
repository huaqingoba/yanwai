package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.GlassMaterial
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardBackdropTest {
    @Test fun sharedRootRasterIsCappedAtFourHundredPixelsWithoutUpscaling() {
        assertEquals(AnalysisCardBackdrop.PixelSize(164, 360), AnalysisCardBackdrop.captureSize(1440, 3168))
        assertEquals(AnalysisCardBackdrop.PixelSize(360, 203), AnalysisCardBackdrop.captureSize(1920, 1080))
        assertEquals(AnalysisCardBackdrop.PixelSize(320, 180), AnalysisCardBackdrop.captureSize(320, 180))
        assertNull(AnalysisCardBackdrop.captureSize(0, 180))
        assertNull(AnalysisCardBackdrop.captureSize(320, 0))
        assertEquals(360, AnalysisCardBackdrop.MAX_CAPTURE_EDGE)
        assertEquals(24, GlassMaterial.SAMPLE_BLEED_DP)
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
        assertTrue(capture.contains("fun snapshotAnalysisRoot(source: View, width: Int, height: Int)"))
        assertTrue(capture.contains("source.draw(canvas)"))
        assertTrue(capture.contains("Capture(bitmap, area, width, height, sigmaScreenPx)"))
        val binding = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(binding.contains("GlassBackdrop.snapshotAnalysisRoot(root, size.width, size.height)"))
        assertTrue(binding.contains("executor.execute"))
        assertTrue(binding.indexOf("executor.execute") < binding.indexOf("image.use { it.prepare() }"))
        assertTrue(binding.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(binding.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(binding.contains("members.keys.filter { it.isCardVisible(root) }.toList().forEach"))
        assertFalse(binding.contains("GlassBackdrop.snapshot(root, card"))
        assertFalse(binding.contains("GlassBlur.pyramid"))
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
}
