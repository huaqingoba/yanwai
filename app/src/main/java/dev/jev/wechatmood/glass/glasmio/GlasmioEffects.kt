/*
 * Copyright 2026 NEORUAA and Glasmio contributors.
 * Adapted from glasmio-glass render/effects/Blur.kt, ColorFilter.kt and Vibrancy.kt.
 * SPDX-License-Identifier: Apache-2.0. Modified for 言外 p117 native Views.
 */
package dev.jev.wechatmood.glass.glasmio

import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build

/** Glasmio's blur policy: radius is a RenderEffect radius and is never installed on software Canvas. */
internal object GlasmioBlurEffect {
    fun create(radiusPx: Float): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31 || !radiusPx.isFinite() || radiusPx <= 0f) return null
        return RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP)
    }
}

/** Glasmio's effect chain ordering: each new stage samples the previous stage's output. */
internal object GlasmioEffectChain {
    fun chain(input: RenderEffect?, next: RenderEffect): RenderEffect =
        input?.let { RenderEffect.createChainEffect(next, it) } ?: next
}

/** Portable YCC vibrancy transfer from Glasmio's Vibrancy.kt. */
internal const val GlasmioVibrancyShader = """
uniform shader content;
uniform float saturation;
half4 main(float2 p) {
    half4 c = content.eval(p);
    if (c.a <= 0.0001) return c;
    float3 rgb = float3(c.rgb / c.a);
    float y = dot(rgb, float3(0.2126, 0.7152, 0.0722));
    return half4(half3(clamp(y + saturation * (rgb - y), 0.0, 1.0)) * c.a, c.a);
}
"""

/** Color-filter alpha transfer retained from Glasmio ColorFilter.kt; API 37 returns an effect. */
internal object GlasmioColorFilterPolicy {
    fun alphaMatrix(alpha: Float): FloatArray {
        val value = alpha.coerceIn(0f, 1f)
        return floatArrayOf(1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, value, 0f)
    }
}
