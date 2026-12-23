package dev.jev.wechatmood.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuGlassPolicyTest {
    @Test fun apiAndCanvasPolicySelectTheExpectedBackendTier() {
        assertEquals(GpuGlassGeometry.EffectTier.CPU, GpuGlassGeometry.effectTier(28, true))
        assertEquals(GpuGlassGeometry.EffectTier.CPU, GpuGlassGeometry.effectTier(31, false))
        assertEquals(GpuGlassGeometry.EffectTier.BLUR_ONLY, GpuGlassGeometry.effectTier(31, true))
        assertEquals(GpuGlassGeometry.EffectTier.BLUR_ONLY, GpuGlassGeometry.effectTier(32, true))
        assertEquals(GpuGlassGeometry.EffectTier.BLUR_LENS, GpuGlassGeometry.effectTier(33, true))
    }

    @Test fun uniformsKeepLocalOffsetNegativeRefractionAndScaleSynchronized() {
        val geometry = requireNotNull(GpuGlassGeometry.compute(1_000, 800, 300, 200, 100f, 200f, 24f))
        val uniforms = GpuGlassGeometry.uniforms(300, 200, geometry, 24f, 2f, .5f)
        assertEquals(150f, uniforms.sizeWidth, 0f)
        assertEquals(100f, uniforms.sizeHeight, 0f)
        assertEquals(-12f, uniforms.offsetX, 0f)
        assertEquals(-12f, uniforms.offsetY, 0f)
        assertEquals(12f, uniforms.cornerRadius, 0f)
        assertEquals(8f, uniforms.refractionHeight, 0f)
        assertEquals(-12f, uniforms.refractionAmount, 0f)
        assertEquals(0f, uniforms.depthEffect, 0f)
        assertEquals(8f, uniforms.blurRadius, 0f)
        assertTrue(uniforms.chromaticAberration > 0f)
        assertTrue(uniforms.highlightStrength > 0f)
    }

    @Test fun renderNodeUsesTheSingleSharedLensSourceAndRequiredChainOrder() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(source.contains("GlassLensShader.SOURCE"))
        assertTrue(source.contains("RenderEffect.createChainEffect(lensEffect, blur)"))
        assertTrue(source.contains("setFloatUniform(\"offset\", uniforms.offsetX, uniforms.offsetY)"))
        assertTrue(source.contains("setFloatUniform(\"refractionAmount\", uniforms.refractionAmount)"))
        assertTrue(source.contains("@RequiresApi(33)"))
    }
}
