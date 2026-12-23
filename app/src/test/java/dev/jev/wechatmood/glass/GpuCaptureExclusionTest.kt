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
        assertTrue(source.contains("attachedCards.toList().filter {"))
        assertTrue(source.contains("it.isAttachedToWindow"))
        assertTrue(source.contains("it.windowToken === sourceWindow"))
        assertTrue(source.contains("withGpuCaptureExcluded"))
        assertTrue(source.contains("if (!excludingGpuCapture) backdropCapture?.updateVisibility()"))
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
