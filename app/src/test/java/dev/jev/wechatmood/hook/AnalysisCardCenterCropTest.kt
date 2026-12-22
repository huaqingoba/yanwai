package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class AnalysisCardCenterCropTest {
    @Test fun bleedAreaMapsCapturePixelsDirectlyIntoCardLocalCoordinates() {
        val area = requireNotNull(AnalysisCardBackdrop.mapping(240, 160, -24f, -24f, 360f, 240f))
        assertEquals(1.5f, area.scaleX, 0f)
        assertEquals(1.5f, area.scaleY, 0f)
        // Bitmap origin maps to the capture's local bleed; the card body starts at 24px in texture space.
        assertEquals(-24f, area.translateX, 0f)
        assertEquals(-24f, area.translateY, 0f)
    }

    @Test fun heightChangesScaleTheCaptureToItsRecordedAreaWithoutStretchingEitherAxis() {
        val cases = listOf(
            intArrayOf(480, 240) to (360f to 180f),
            intArrayOf(240, 480) to (180f to 360f),
            intArrayOf(120, 80) to (300f to 200f),
        )
        for ((pixels, area) in cases) {
            val (iw, ih) = pixels
            val (aw, ah) = area
            val mapping = requireNotNull(AnalysisCardBackdrop.mapping(iw, ih, -12f, -8f, aw, ah))
            assertEquals(mapping.scaleX, mapping.scaleY, 0f)
            assertTrue(mapping.scaleX > 0f)
            assertEquals(-12f, mapping.translateX, 0f)
            assertEquals(-8f, mapping.translateY, 0f)
        }
    }

    @Test fun invalidCaptureOrGeometryCannotCreateAShaderTransform() {
        assertNull(AnalysisCardBackdrop.mapping(0, 10, 0f, 0f, 100f, 100f))
        assertNull(AnalysisCardBackdrop.mapping(10, 0, 0f, 0f, 100f, 100f))
        assertNull(AnalysisCardBackdrop.mapping(10, 10, 0f, 0f, 0f, 100f))
        assertNull(AnalysisCardBackdrop.mapping(10, 10, 0f, 0f, 100f, Float.POSITIVE_INFINITY))
    }
}
