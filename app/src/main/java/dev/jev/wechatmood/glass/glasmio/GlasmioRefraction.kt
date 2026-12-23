/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * Portions retain their upstream Kyant / AndroidLiquidGlass attribution.
 * SPDX-License-Identifier: Apache-2.0
 *
 * Adapted from NEORUAA/Glasmio glasmio-glass. Compose APIs were removed;
 * Glasmio AGSL and scalar glass optics remain portable to Android Views.
 * Modified for 言外 p117 native-view rendering.
 */

package dev.jev.wechatmood.glass.glasmio

/**
 * Scalar transfer recovered from iOS 27 QuartzCore's glass_background_{sdf_,}r AIR.
 * Coordinates, inverse heights and signed amplitudes use the same effect-texture units.
 */
internal const val GlasmioGlassRefractionFunctions = """
float nativeGlassDisplacement(float signedDistance, float inverseHeight, float signedAmount) {
    float u = clamp(-signedDistance * inverseHeight, 0.0, 1.0);
    return signedAmount * (1.0 - clamp(sqrt(u * (2.0 - u)), 0.0, 1.0));
}
float2 nativeGlassDisplacementNormal(float2 gradient, float4 displacementMatrix) {
    return float2(dot(gradient, displacementMatrix.xy), dot(gradient, displacementMatrix.zw));
}
float nativeGlassRefractionWeight(float signedDistance, float threshold0, float threshold1, float opacity) {
    float width = threshold1 - threshold0;
    float progress = width != 0.0 ? clamp((signedDistance - threshold0) / width, 0.0, 1.0)
        : step(threshold1, signedDistance);
    return opacity * progress;
}
float2 nativeGlassAberrationNormal(float2 gradient, float4 matrix, float2 direction) {
    return float2(
        dot(float2(dot(matrix.zw, direction), direction.x * matrix.w - direction.y * matrix.z), gradient),
        dot(float2(dot(matrix.xy, direction), direction.x * matrix.y - direction.y * matrix.x), gradient)
    );
}
"""

/** The caller supplies nativeGlassSample(coordinate, radius) for its source-filter graph. */
internal const val GlasmioGlassSpectralFunctions = """
float3 nativeGlassStraightColor(half4 color) {
    float3 rgb = float3(color.rgb);
    rgb = float3(abs(rgb.r) < 0.000001 ? 0.0 : rgb.r,
        abs(rgb.g) < 0.000001 ? 0.0 : rgb.g, abs(rgb.b) < 0.000001 ? 0.0 : rgb.b);
    return rgb / max(float(color.a), 0.000001);
}
half4 nativeGlassAberrate(float2 coordinate, float2 delta, float radius) {
    float3 result = float3(0.0);
    float alpha = 0.0;
    for (int band = 0; band < 7; ++band) {
        float offset = (3.0 - float(band)) * (1.0 / 3.0);
        half4 sampleColor = nativeGlassSample(coordinate + delta * offset, radius);
        float3 s = nativeGlassStraightColor(sampleColor);
        float rw = max(1.0 - float(band) * (1.0 / 3.0), 0.0) * 0.5;
        float gw = max(1.0 - abs(float(band) - 3.0) * (1.0 / 3.0), 0.0) * (1.0 / 3.0);
        float bw = max(1.0 - float(6 - band) * (1.0 / 3.0), 0.0) * 0.5;
        result += float3(s.r * rw, s.g * gw, s.b * bw);
        alpha += float(sampleColor.a);
    }
    alpha /= 7.0;
    // Literal premultiplied-mode shuffle in aberrate_texture's AIR. Opaque sources keep alpha 1.
    return half4(result.r * alpha, result.g * alpha, result.b, alpha * alpha);
}
"""

/** Explicit custom control optics retained independently of the recovered material defaults. */
internal const val GlasmioCustomGlassChromaticFunctions = """
float2 customGlassChromaticVector(float2 displacement, float2 point, float2 halfExtent) {
    float crossTerm = clamp(point.x * point.y / max(halfExtent.x * halfExtent.y, 0.0001), -1.0, 1.0);
    return displacement * crossTerm;
}
"""

internal const val GlasmioGlassRefractionShader = GlasmioGlassSdfShader + GlasmioGlassRefractionFunctions + """
uniform shader content;
uniform float capturePadding;
uniform float height;
uniform float amount;
uniform float outerHeight;
uniform float outerAmount;
uniform float refractionOpacity;
uniform float refractionEdgeWidth;
uniform float depthEffect;
uniform float chromatic;
half4 nativeGlassSample(float2 coordinate, float radius) { return content.eval(coordinate); }
""" + GlasmioGlassSpectralFunctions + GlasmioCustomGlassChromaticFunctions + """
half4 main(float2 coordinate) {
    float2 p = coordinate - capturePadding;
    float3 field = glassField(p, depthEffect * 0.5);
    float sd = field.x;
    if (sd > 0.0 || -sd >= max(height, outerHeight)) return content.eval(coordinate);
    float innerDistance = nativeGlassDisplacement(sd, 1.0 / max(height, 0.001), -amount);
    float2 displacement = field.yz * innerDistance;
    half4 result = nativeGlassSample(coordinate + displacement, 0.0);
    if (chromatic > 0.5) {
        // The legacy caller-controlled vector is not an inferred UIKit uniform default.
        result = nativeGlassAberrate(coordinate + displacement,
            customGlassChromaticVector(displacement, p - size * 0.5, size * 0.5), 0.0);
    }
    if (outerHeight > 0.0 && outerAmount != 0.0 && refractionOpacity > 0.0) {
        float outerDistance = nativeGlassDisplacement(sd, 1.0 / outerHeight, outerAmount);
        half4 outer = nativeGlassSample(coordinate + field.yz * outerDistance, 0.0);
        float weight = nativeGlassRefractionWeight(sd, -refractionEdgeWidth, 0.0, refractionOpacity);
        result = mix(result, outer, half(weight));
    }
    return result;
}
"""
