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
        assertEquals(24f, uniforms.refractionHeight, 0f)
        assertEquals(-32f, uniforms.refractionAmount, 0f)
        assertEquals(0f, uniforms.depthEffect, 0f)
        assertEquals(8f, uniforms.blurRadius, 0f)
        assertEquals(1f, uniforms.chromaticAberration, 0f)
        assertEquals(1f, uniforms.highlightStrength, 0f)
    }

    @Test fun previewMaterialValuesUseTheSameGpuBlurLensAndPressedConversions() {
        val material = dev.jev.wechatmood.core.GlassMaterialSettings(
            transparency = 50, blur = 120, backgroundOpacity = 175, refraction = 60,
            thickness = 80, highlight = 150, press = 30, dispersion = true,
        )
        val region = GpuGlassGeometry.Rect(0f, 0f, 300f, 180f)
        val uniforms = GpuGlassGeometry.uniforms(300, 180,
            GpuGlassGeometry.Geometry(0f, 0f, region, 0f, 0f), 24f, 3f,
            material = material, pressed = true)
        assertEquals(28.8f, uniforms.blurRadius, .0001f) // 8dp * blur/100 * density
        assertEquals(57.6f, uniforms.refractionHeight, .0001f) // 24dp * thickness/100 * density
        assertEquals(-86.4f, uniforms.refractionAmount, .0001f) // 32dp * (refraction + press)/100 * density
        assertEquals(1f, uniforms.chromaticAberration, 0f)
        assertEquals(1.5f, uniforms.highlightStrength, 0f)
        assertEquals(0.5f, uniforms.transparency, 0f)

        val noDispersion = GpuGlassGeometry.uniforms(300, 180,
            GpuGlassGeometry.Geometry(0f, 0f, region, 0f, 0f), 24f, 3f,
            material = material.copy(dispersion = false))
        assertEquals(0f, noDispersion.chromaticAberration, 0f)
    }

    @Test fun renderNodeUsesTheSingleSharedLensSourceAndRequiredChainOrder() {
        val source = java.io.File("src/main/java/dev/jev/wechatmood/glass/GpuGlassBackdrop.kt").readText()
        assertTrue(source.contains("GlassLensShader.SOURCE"))
        assertTrue(source.contains("RenderEffect.createChainEffect(lensEffect, blur)"))
        assertTrue(source.contains("setFloatUniform(\"offset\", uniforms.offsetX, uniforms.offsetY)"))
        assertTrue(source.contains("setFloatUniform(\"refractionAmount\", uniforms.refractionAmount)"))
        assertTrue(source.contains("@RequiresApi(33)"))
        val update = source.substringAfter("private class Api33Lens(blurRadius: Float)")
            .substringBefore("private fun blurEffect")
        for (uniform in listOf("sizeWidth", "sizeHeight", "offsetX", "offsetY", "cornerRadius",
            "refractionHeight", "refractionAmount", "depthEffect", "chromaticAberration",
            "highlightStrength", "transparency", "density")) {
            assertTrue("GPU uniform cache includes $uniform", update.contains("uniforms.$uniform"))
        }
        assertTrue(update.contains("if (!values.contentEquals(last))"))
        assertTrue(update.contains("MoodLog.d(\"GLASS_LENS_UNIFORMS h="))
        assertTrue(source.contains("UNIFORM_LOG_INTERVAL_MS = 500L"))
    }
}
