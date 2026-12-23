package dev.jev.wechatmood.hook

import dev.jev.wechatmood.glass.GlassMaterial
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AnalysisCardBackdropTest {
    @Test fun localCaptureMappingPreservesBleedAndDoesNotCenterCropCardPixels() {
        val mapping = requireNotNull(AnalysisCardBackdrop.mapping(240, 160, -24f, -24f, 360f, 240f))
        assertEquals(1.5f, mapping.scaleX, 0f)
        assertEquals(1.5f, mapping.scaleY, 0f)
        assertEquals(-24f, mapping.translateX, 0f)
        assertEquals(-24f, mapping.translateY, 0f)
        assertEquals(24, GlassMaterial.SAMPLE_BLEED_DP)
        assertNull(AnalysisCardBackdrop.mapping(0, 160, 0f, 0f, 300f, 180f))
        assertNull(AnalysisCardBackdrop.mapping(240, 160, Float.NaN, 0f, 300f, 180f))
    }

    @Test fun captureIsCardLocalHighResolutionAndBlurPreparationRunsOnlyOnTheWorker() {
        val capture = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertTrue(capture.contains("fun snapshot(source: View, target: View, excludeTarget: Boolean = false)"))
        assertTrue(capture.contains("fun snapshotForLiveFallback(source: View, target: View, excludeTarget: Boolean = false)"))
        assertTrue(capture.contains("allowUnsupportedApi: Boolean"))
        assertTrue(capture.contains("GlassMaterial.SAMPLE_BLEED_DP"))
        assertTrue(capture.contains("area.offset(-x, -y)"))
        assertTrue(capture.contains("target.alpha = 0f"))
        assertTrue(capture.contains("fun prepare(): GlassBackdrop"))
        assertTrue(capture.contains("GlassBlur.pyramid(pixels"))
        val material = File("src/main/java/dev/jev/wechatmood/glass/GlassMaterial.kt").readText()
        assertTrue(material.contains("const val CAPTURE_WIDTH = 720"))
        assertTrue(material.contains("const val CAPTURE_HEIGHT = 1400"))
        assertTrue(capture.contains("GlassBackdrop.prepare(input, area, sigmaScreenPx)"))
        assertTrue(capture.contains("val sigmaScreenPx = density * ModulePrefs.glassMaterial.blurSigmaDp()"))
        assertTrue(capture.contains("image.use { it.prepare() }" ).not()) // worker boundary is in the view owner.
        val binding = File("src/main/java/dev/jev/wechatmood/hook/AnalysisCardBackdropCapture.kt").readText()
        assertTrue(binding.contains("image.use { it.prepare() }"))
        assertTrue(binding.indexOf("executor.execute") < binding.indexOf("image.use { it.prepare() }"))
        assertFalse(binding.contains("GlassBlur.pyramid"))
    }

    @Test fun momentsCardsKeepTheirGradientPathAndChatCardsRetainTheirOpacityPalette() {
        assertEquals(AnalysisCardBackdrop.topColor(true, 88, true), AnalysisCardBackdrop.colors(true, 88, true).first)
        assertNotEquals(AnalysisCardBackdrop.topColor(true, 88, true),
            AnalysisCardBackdrop.momentsTopColor(true, 88, true))
        assertNotEquals(AnalysisCardBackdrop.bottomColor(true, 88, false),
            AnalysisCardBackdrop.momentsBottomColor(true, 88, false))
        assertTrue(AnalysisCardBackdrop.momentsStrokeColor(true) ushr 24 > 0x32)
        assertTrue(AnalysisCardBackdrop.momentsStrokeColor(false) ushr 24 > 0x32)
        val view = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        assertTrue(view.contains("if (momentsSurface) return"))
        assertTrue(view.contains(".takeUnless { momentsSurface }"))
    }
}
