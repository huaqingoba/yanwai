package dev.jev.wechatmood.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GpuGlassGeometryTest {
    @Test fun regionUsesTargetOffsetAndBleedInSourceCoordinates() {
        val geometry = requireNotNull(GpuGlassGeometry.compute(
            sourceWidth = 1_000,
            sourceHeight = 800,
            targetWidth = 300,
            targetHeight = 200,
            targetLeftInSource = 100f,
            targetTopInSource = 200f,
            bleedPx = 24f,
        ))
        assertEquals(76f, geometry.region.left, 0f)
        assertEquals(176f, geometry.region.top, 0f)
        assertEquals(424f, geometry.region.right, 0f)
        assertEquals(424f, geometry.region.bottom, 0f)
        assertEquals(-24f, geometry.drawX, 0f)
        assertEquals(-24f, geometry.drawY, 0f)
    }

    @Test fun regionClipsAtSourceEdgesAndKeepsDrawableLocalOffset() {
        val geometry = requireNotNull(GpuGlassGeometry.compute(
            sourceWidth = 320,
            sourceHeight = 240,
            targetWidth = 100,
            targetHeight = 90,
            targetLeftInSource = -10f,
            targetTopInSource = -20f,
            bleedPx = 24f,
        ))
        assertEquals(0f, geometry.region.left, 0f)
        assertEquals(0f, geometry.region.top, 0f)
        assertEquals(114f, geometry.region.right, 0f)
        assertEquals(94f, geometry.region.bottom, 0f)
        assertEquals(10f, geometry.drawX, 0f)
        assertEquals(20f, geometry.drawY, 0f)
    }

    @Test fun recordedRegionCoversClippedBleedAtSourceEdgesAndReusesContainedTargets() {
        val source = GpuGlassGeometry.Rect(0f, 0f, 1_440f, 3_168f)
        val edgeTarget = requireNotNull(GpuGlassGeometry.compute(1_440, 3_168, 1_440, 3_168,
            0f, 0f, 300f)).region
        assertEquals(source, edgeTarget)
        assertEquals(true, GpuGlassGeometry.contains(source, edgeTarget))
        assertEquals(false, GpuGlassGeometry.contains(
            GpuGlassGeometry.Rect(0f, 0f, 1_000f, 2_000f), edgeTarget))
    }

    @Test fun emptyAndInvalidRegionsAreRejected() {
        assertNull(GpuGlassGeometry.compute(0, 100, 20, 20, 0f, 0f, 24f))
        assertNull(GpuGlassGeometry.compute(100, 100, 20, 20, 200f, 0f, 24f))
        assertNull(GpuGlassGeometry.compute(100, 100, 20, 20, Float.NaN, 0f, 24f))
        assertNull(GpuGlassGeometry.nodeSize(GpuGlassGeometry.Rect(0f, 0f, 20f, 20f), .25f))
    }

    @Test fun nodeDimensionsCeilTheSelectedScaleWithoutChangingTheRegionFormula() {
        val region = GpuGlassGeometry.Rect(1.2f, 2.3f, 11.7f, 22.8f)
        assertEquals(GpuGlassGeometry.NodeSize(11, 21), GpuGlassGeometry.nodeSize(region, 1f))
        assertEquals(GpuGlassGeometry.NodeSize(6, 11), GpuGlassGeometry.nodeSize(region, .5f))
    }

    @Test fun auraPaddingSubtractsRefractionHeightAndCaptureBleedCoversPressDisplacement() {
        assertEquals(0f, GpuGlassGeometry.auraEffectPaddingPx(0f, 3f, 24f), 0f)
        assertEquals(5f, GpuGlassGeometry.auraEffectPaddingPx(0f, 8f, 3f), 0f)
        assertEquals(7f, GpuGlassGeometry.auraEffectPaddingPx(10f, 3f, 3f), 0f)
        val bleed = GpuGlassGeometry.requiredCaptureBleedPx(2f,
            dev.jev.wechatmood.core.GlassMaterialSettings.DEFAULT, minimumBleedPx = 24f)
        assertEquals(68.4f, bleed, .0001f) // 24dp * press P1.3 + 3dp blur, at density2.
    }
}
