package dev.jev.wechatmood.glass

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuCaptureExclusionTest {
    @Test fun hardwareRecordingExcludesEveryAttachedCardInsteadOfItsDrawOverride() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        val record = source.substringAfter("private fun recordSource(").substringBefore("private fun geometry(")
        assertTrue(record.contains("FrostedAnalysisView.withGpuCaptureExcluded"))
        assertFalse(record.contains("FrostedAnalysisView.capturing ="))
        assertTrue(record.contains("target.alpha = 0f"))
    }

    @Test fun registryCoversAllCardsAndAvoidsVisibilityCallbackReentrancy() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/FrostedAnalysisView.kt").readText()
        assertTrue(source.contains("attachedCards.add(card)"))
        assertTrue(source.contains("attachedCards.remove(card)"))
        assertTrue(source.contains("attachedCards.toList()"))
        assertTrue(source.contains("withGpuCaptureExcluded"))
        assertTrue(source.contains("if (!excludingGpuCapture) backdropCapture?.updateVisibility()"))

        val capture = source.substringAfter("internal fun withGpuCaptureExcluded(source: View, block: () -> Unit) {")
            .substringBefore("        internal fun refreshAttachedMaterials()")
        assertFalse(capture.contains("visibility ="))
        assertTrue(capture.contains("val previousCapturing = capturing"))
        assertTrue(capture.contains("capturing = true"))
        assertTrue(capture.contains("capturing = previousCapturing"))
        assertTrue(capture.contains("val previousExcludingGpuCapture = excludingGpuCapture"))
        assertTrue(capture.contains("excludingGpuCapture = true"))
        assertTrue(capture.contains("excludingGpuCapture = previousExcludingGpuCapture"))

        val draw = source.substringAfter("    override fun draw(canvas: Canvas) {")
            .substringBefore("    private data class Snapshot")
        assertTrue(draw.trimStart().startsWith("if (capturing) return"))
    }

    @Test fun everySoftwareHostViewCaptureSkipsAnalysisCards() {
        val backdrop = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertEquals(2, Regex("FrostedAnalysisView\\.withGpuCaptureExcluded\\(source\\)")
            .findAll(backdrop).count())
        val chat = File("src/main/java/dev/jev/wechatmood/hook/ChatPreviewBackdrop.kt").readText()
        assertTrue(chat.contains("FrostedAnalysisView.withGpuCaptureExcluded(root) { root.draw(canvas) }"))
        val media = File("src/main/java/dev/jev/wechatmood/hook/MediaImage.kt").readText()
        assertEquals(2, Regex("FrostedAnalysisView\\.withGpuCaptureExcluded\\(source\\)")
            .findAll(media).count())
    }
}
