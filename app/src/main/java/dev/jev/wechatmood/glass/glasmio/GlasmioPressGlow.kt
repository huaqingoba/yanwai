/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * Adapted from NEORUAA/Glasmio PressHighlightRenderer.kt.
 * SPDX-License-Identifier: Apache-2.0. Modified for native View bounds.
 */
package dev.jev.wechatmood.glass.glasmio

internal const val GlasmioNativePressGlowApplyFunctions = """
half4 nativeApplyPressGlow(half4 target, float bigOpacity, float littleOpacity, float gain) {
    float4 result = float4(target);
    result = nativeVibrantColorMatrixApplyOver(float4(0.0, 0.0, 0.0, bigOpacity), result, result,
        float4(1.1575000286, -0.1430999935, -0.0143999998, 0.0),
        float4(-0.0425000004, 1.0569999218, -0.0144999996, 0.0),
        float4(-0.0425999984, -0.1429999918, 1.1855999231, 0.0),
        float4(0.0, 0.0, 0.0, 1.0), float4(.0499999970, .0499999970, .0499999970, 0.0), float2(0.0, 0.0));
    result = nativeVibrantColorMatrixApplyOver(float4(0.0, 0.0, 0.0, littleOpacity), result, result,
        float4(float3(1.3937, -0.3577, -0.0360) * gain, 0.0),
        float4(float3(-0.1063, 1.1424, -0.0361) * gain, 0.0),
        float4(float3(-0.1064, -0.3575, 1.4639) * gain, 0.0),
        float4(0.0, 0.0, 0.0, 1.0), float4(0.0), float2(0.0, 0.0));
    return half4(result);
}
"""

internal const val GlasmioNativePressGlowMaskFunctions = """
uniform float2 pressCenter;
uniform float2 pressRadius;
uniform float2 pressOpacity;
uniform float pressDodgeGain;
uniform float4 pressBounds;
uniform float pressRoundBounds;
uniform float2 pressWashRadii;
float nativePressBigMask(float2 p) {
    if (min(pressWashRadii.x, pressWashRadii.y) > 0.0) {
        float2 extent = (pressBounds.zw - pressBounds.xy) * 0.5;
        float3 field = nativeGlassRoundedField(p - pressBounds.xy - extent, extent, pressWashRadii, 0.0);
        float aa = max(abs(field.y) + abs(field.z), 0.0001);
        return clamp(0.5 - field.x / aa, 0.0, 1.0);
    }
    if (pressRoundBounds > 0.5) {
        float2 halfSize = max((pressBounds.zw - pressBounds.xy) * 0.5, float2(0.0001));
        float2 local = (p - pressBounds.xy - halfSize) / halfSize;
        return clamp(0.5 + (1.0 - length(local)) * min(halfSize.x, halfSize.y), 0.0, 1.0);
    }
    return step(pressBounds.x, p.x) * step(pressBounds.y, p.y)
        * step(p.x, pressBounds.z) * step(p.y, pressBounds.w);
}
float nativePressShadow(float2 p) {
    float normalizedDistance = length((p - pressCenter) / max(pressRadius, float2(0.0001)));
    float x = min(normalizedDistance, 5.0);
    float z = x * x;
    float integral = 3.32834397e-16;
    integral = integral * z + 9.64113704e-14;
    integral = integral * z + 2.17530282e-11;
    integral = integral * z + 3.68878572e-9;
    integral = integral * z + 4.48217776e-7;
    integral = integral * z + 0.0000364921361;
    integral = integral * z + 0.00179845968;
    integral = integral * z + 0.0451020040;
    integral = integral * z + 0.393469334;
    return clamp(exp(-0.5 * z) * integral, 0.0, 1.0);
}
half4 nativePressGlow(half4 target, float2 p) {
    return nativeApplyPressGlow(target, pressOpacity.x * nativePressBigMask(p),
        pressOpacity.y * nativePressShadow(p), pressDodgeGain);
}
"""

internal const val GlasmioPressGlowShader = GlasmioGlassSdfFunctions +
    GlasmioNativeVibrantColorMatrixFunctions + GlasmioNativePressGlowApplyFunctions +
    GlasmioNativePressGlowMaskFunctions + """
uniform shader content;
half4 main(float2 p) { return nativePressGlow(content.eval(p), p); }
"""
