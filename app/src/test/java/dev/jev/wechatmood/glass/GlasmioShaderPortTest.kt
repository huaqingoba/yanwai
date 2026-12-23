package dev.jev.wechatmood.glass

import dev.jev.wechatmood.glass.glasmio.GlasmioGlassRefractionShader
import dev.jev.wechatmood.glass.glasmio.GlasmioGlassSdfShader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GlasmioShaderPortTest {
    @Test fun refractionKeepsTheGlasmioSdfSevenBandAndOuterRayFormula() {
        val source = File("src/main/java/dev/jev/wechatmood/glass/glasmio/GlasmioRefraction.kt").readText()
        for (name in listOf("nativeGlassDisplacement", "nativeGlassAberrate", "glassField(p, depthEffect * 0.5)",
            "capturePadding", "refractionOpacity", "outerHeight", "outerAmount")) assertTrue(source.contains(name))
        assertTrue(GlasmioGlassRefractionShader.contains("float2 p = coordinate - capturePadding"))
        assertTrue(GlasmioGlassRefractionShader.contains("nativeGlassDisplacement(sd, 1.0 / max(height, 0.001), -amount)"))
        assertTrue(GlasmioGlassRefractionShader.contains("nativeGlassRefractionWeight(sd, -refractionEdgeWidth, 0.0, refractionOpacity)"))
        assertTrue(GlasmioGlassRefractionShader.contains("for (int band = 0; band < 7; ++band)"))
        assertTrue(GlasmioGlassRefractionShader.contains("nativeGlassStraightColor(sampleColor)"))
        assertEquals(setOf("content", "size", "cornerRadii", "capturePadding", "height", "amount",
            "outerHeight", "outerAmount", "refractionOpacity", "refractionEdgeWidth", "depthEffect", "chromatic"),
            Regex("uniform (?:shader|float\\w*)\\s+([A-Za-z][A-Za-z0-9]*)")
                .findAll(GlasmioGlassRefractionShader).map { it.groupValues[1] }.toSet())
    }

    @Test fun nativeHighlightInnerShadowAndVibrantTransfersAreIncludedWithoutCompose() {
        val root = File("src/main/java/dev/jev/wechatmood/glass/glasmio")
        val code = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { it.readText() }
        for (token in listOf("NativeCasdfHighlight", "GlasmioNativeInnerShadowMain",
            "nativeGaussianTail", "nativeVibrantColorMatrixApply", "layout(color) uniform half4 color"))
            assertTrue(token, code.contains(token))
        assertTrue(GlasmioGlassSdfShader.contains("float3 glassField(float2 p, float normalMix)"))
        assertTrue(GlasmioGlassSdfShader.contains("cornerRadii"))
        assertFalse(code.contains("androidx.compose"))
        assertTrue(code.contains("SPDX-License-Identifier: Apache-2.0"))
        assertTrue(code.contains("Copyright 2026 NEORUAA"))
        val press = File("src/main/java/dev/jev/wechatmood/glass/glasmio/GlasmioPressGlow.kt").readText()
        for (token in listOf("nativePressBigMask", "nativePressShadow", "nativeApplyPressGlow",
            "exp(-0.5 * z)", "nativeVibrantColorMatrixApplyOver")) assertTrue(token, press.contains(token))
    }
}
