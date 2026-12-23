/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * Adapted from NEORUAA/Glasmio glasmio-glass NavigationGlassMaterial and
 * NavigationGlassGeometry. SPDX-License-Identifier: Apache-2.0.
 * Modified for 言外 p117 native Android Views.
 */
package dev.jev.wechatmood.glass.glasmio

import kotlin.math.max
import kotlin.math.min

/** The two Glasmio navigation materials used by the WeChat input surfaces. */
internal enum class GlasmioMaterial(val frostDp: Float, val shadowDp: Float) {
    RegularSmall(5f, 4f),
    Clear(.75f, 0f),
}

internal data class GlasmioOptics(
    val blurDp: Float,
    val heightDp: Float,
    val amountDp: Float,
    val outerHeightDp: Float,
    val outerAmountDp: Float,
    val refractionOpacity: Float = .6f,
)

/** Port of Glasmio's measured NavigationGlassGeometryProfile scalar formulas. */
internal object GlasmioMaterialGeometry {
    fun optics(minDimensionDp: Float, material: GlasmioMaterial,
        settings: dev.jev.wechatmood.core.GlassMaterialSettings = dev.jev.wechatmood.core.GlassMaterialSettings.DEFAULT): GlasmioOptics {
        val extent = minDimensionDp.takeIf { it.isFinite() && it > 0f } ?: 50f
        val native = if (material == GlasmioMaterial.Clear) {
            GlasmioOptics(.75f, 18f, 32.5f, 6.25f, 10f)
        } else {
            GlasmioOptics(5f, min(extent * .25f, 20f), min(extent * .5f, 60f),
                max(16f, extent * .2f), max(16f, extent * .25f))
        }
        val value = settings.normalized
        return native.copy(blurDp = native.blurDp * value.blur / 100f,
            heightDp = native.heightDp * value.thickness / 100f,
            amountDp = native.amountDp * value.refraction / 100f,
            outerHeightDp = native.outerHeightDp * value.thickness / 100f,
            outerAmountDp = native.outerAmountDp * value.refraction / 100f)
    }

    fun pressBlurDp(progress: Float): Float {
        val press = progress.coerceIn(0f, 1f)
        val eased = press * press * (3f - 2f * press)
        return 8f + (2f - 8f) * eased
    }

    fun captureBleedPx(optics: GlasmioOptics, density: Float): Float =
        (optics.blurDp + max(optics.amountDp, optics.outerAmountDp)) * density
}

/** The measured source tint stacks in NavigationGlassMaterial, in draw order. */
internal data class GlasmioTint(val color: Int, val alpha: Float, val blend: GlasmioBlend)
internal enum class GlasmioBlend { SrcOver, Plus, Luminosity }

internal object GlasmioNavigationFills {
    fun fills(material: GlasmioMaterial, dark: Boolean): List<GlasmioTint> = when (material) {
        GlasmioMaterial.RegularSmall -> if (dark) listOf(
            GlasmioTint(0xFF999999.toInt(), .17f, GlasmioBlend.Luminosity),
        ) else listOf(
            GlasmioTint(0xFF000000.toInt(), .25f, GlasmioBlend.SrcOver),
            GlasmioTint(0xFFFFFFFF.toInt(), .25f, GlasmioBlend.SrcOver),
            GlasmioTint(0xFF444444.toInt(), .6f, GlasmioBlend.Plus),
            GlasmioTint(0xFFF8F8F8.toInt(), .2f, GlasmioBlend.Luminosity),
        )
        GlasmioMaterial.Clear -> listOf(
            GlasmioTint(0xFF101010.toInt(), 1f, GlasmioBlend.Plus),
            GlasmioTint(0xFFFFFFFF.toInt(), .04f, GlasmioBlend.Luminosity),
        )
    }
}

/** Apache-licensed native vibrancy matrix transfer retained from Glasmio. */
internal const val GlasmioNativeVibrantColorMatrixFunctions = """
float4 nativeVibrantColorMatrixApply(float4 mask, float4 sampledBackdrop,
    float4 row0, float4 row1, float4 row2, float4 row3, float4 bias, float2 clampParameters) {
    float4 inputColor = float4(sampledBackdrop.rgb / max(sampledBackdrop.a, 0.000001), sampledBackdrop.a);
    float4 transformed = float4(dot(row0, inputColor), dot(row1, inputColor),
        dot(row2, inputColor), dot(row3, inputColor)) + bias;
    float matrixAlpha = clamp(transformed.a, 0.0, 1.0);
    float4 result = float4(transformed.rgb * matrixAlpha, matrixAlpha) * mask.a;
    if (clampParameters.x > 0.0) {
        float3 straight = result.rgb / max(result.a, 0.000001);
        if (clampParameters.y > 0.0) {
            float maximum = max(max(straight.r, straight.g), straight.b);
            if (maximum > clampParameters.x) straight *= clampParameters.x / maximum;
        } else {
            straight = clamp(straight, float3(-0.75), float3(clampParameters.x));
        }
        result.rgb = straight * result.a;
    }
    return result;
}
float4 nativeVibrantColorMatrixApplyOver(float4 mask, float4 sampledBackdrop, float4 destination,
    float4 row0, float4 row1, float4 row2, float4 row3, float4 bias, float2 clampParameters) {
    float4 source = nativeVibrantColorMatrixApply(mask, sampledBackdrop,
        row0, row1, row2, row3, bias, clampParameters);
    return source + destination * (1.0 - source.a);
}
"""

internal data class GlasmioNativeVibrantColorMatrix(val rows: List<FloatArray>, val bias: FloatArray,
    val clampLimit: Float = 1.2f, val preserveHue: Boolean = false) {
    fun configure(shader: android.graphics.RuntimeShader) {
        rows.forEachIndexed { index, row -> shader.setFloatUniform("nativeVibrantRow$index", row) }
        shader.setFloatUniform("nativeVibrantBias", bias)
        shader.setFloatUniform("nativeVibrantClamp", clampLimit, if (preserveHue) 1f else 0f)
    }

    companion object {
        val RegularHighlight = GlasmioNativeVibrantColorMatrix(listOf(
            floatArrayOf(1.1201999187f, -.1894000024f, -.0189999994f, 0f),
            floatArrayOf(-.0562999994f, .9870999455f, -.0190999992f, 0f),
            floatArrayOf(-.0562999994f, -.1893000007f, 1.1574000120f, 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        ), floatArrayOf(.1471000016f, .1471000016f, .1471000016f, 0f))
        val ClearHighlight = GlasmioNativeVibrantColorMatrix(listOf(
            floatArrayOf(1.3191999197f, -.0477999970f, -.0046999999f, 0f),
            floatArrayOf(-.0142000001f, 1.2855999470f, -.0047999998f, 0f),
            floatArrayOf(-.0142000001f, -.0475999974f, 1.3284999132f, 0f),
            floatArrayOf(0f, 0f, 0f, 1f),
        ), floatArrayOf(.1999999881f, .1999999881f, .1999999881f, 0f))
    }
}
