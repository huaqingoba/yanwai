// Rounded-rect SDF/refraction adapted from WeKit's liquid/Lens.kt and Vibrancy.kt,
// compose-miuix-ui contributors / Kyant0/AndroidLiquidGlass (Apache-2.0).
package dev.jev.wechatmood.glass

import android.annotation.TargetApi
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.GlassMaterialSettings

/** One lazy, cached program per liquid surface. Older hosts never construct the API 33 class. */
internal class GlassLensShader {
    private var program: Api33? = null
    private var failed = false

    fun shader(texture: Shader, w: Float, h: Float, radius: Float, density: Float,
        material: GlassMaterialSettings = GlassMaterialSettings.DEFAULT, pressed: Boolean = false): Shader? {
        if (failed || !GlassMaterial.supportsRefraction(Build.VERSION.SDK_INT) ||
            !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f ||
            !radius.isFinite() || !density.isFinite() || density <= 0f) return null
        return runCatching {
            val cached = program ?: Api33().also { program = it }
            cached.shader(texture, w, h, GlassMaterial.radius(w, h, radius), density, material, pressed)
        }.getOrElse { error -> disable(error); null }
    }

    /** A BitmapShader local-matrix change also changes its native input, even at the same identity. */
    fun invalidateInput() { program?.input = null }

    /** Never retry a rejected program on every host frame. The caller retains its bitmap fallback. */
    fun disable(reason: Throwable) {
        if (failed) return
        failed = true
        program = null
        MoodLog.w("GLASS_LENS_DISABLED reason=${reason.javaClass.simpleName}: ${reason.message}")
    }

    fun release() { program = null }

    /** Software canvases/GPU driver failures may reject a valid shader only at draw time. */
    fun draw(canvas: Canvas, bounds: RectF, paint: Paint, texture: Shader,
        radius: Float, density: Float, material: GlassMaterialSettings = GlassMaterialSettings.DEFAULT,
        pressed: Boolean = false): Boolean {
        val effect = shader(texture, bounds.width(), bounds.height(), radius, density, material, pressed) ?: return false
        return try {
            paint.shader = effect
            canvas.drawRect(bounds, paint)
            if (!readyLogged) logReady()
            true
        } catch (error: Exception) { disable(error); false }
        catch (error: LinkageError) { disable(error); false }
        catch (error: OutOfMemoryError) { disable(error); false }
        finally { paint.shader = null }
    }

    @TargetApi(33)
    private class Api33 {
        private val shader = RuntimeShader(SOURCE)
        var input: Shader? = null
        private var width = Float.NaN
        private var height = Float.NaN
        private var lastRadius = Float.NaN
        private var lastDensity = Float.NaN
        private var lastMaterial = FloatArray(0)

        init {
            shader.setFloatUniform("offset", 0f, 0f)
            shader.setFloatUniform("depthEffect", 0f)
        }

        fun shader(texture: Shader, w: Float, h: Float, radius: Float, density: Float,
            material: GlassMaterialSettings, pressed: Boolean): Shader {
            if (input !== texture) { shader.setInputShader("content", texture); input = texture }
            if (w != width || h != height) {
                shader.setFloatUniform("size", w, h)
                width = w; height = h
            }
            if (radius != lastRadius) {
                shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
                lastRadius = radius
            }
            val value = material.normalized
            val values = floatArrayOf(
                value.refractionHeightPx(density), value.refractionAmountPx(density, pressed),
                value.chromaticAberration(), value.highlightAmount(), value.transparencyAmount(),
            )
            if (density != lastDensity || !values.contentEquals(lastMaterial)) {
                shader.setFloatUniform("refractionHeight", values[0])
                // WeKit's lens caller negates the pixel amount: bend inward at the rim.
                shader.setFloatUniform("refractionAmount", -values[1])
                shader.setFloatUniform("chromaticAberration", values[2])
                shader.setFloatUniform("highlightStrength", values[3])
                shader.setFloatUniform("transparency", values[4])
                lastDensity = density
                lastMaterial = values
            }
            return shader
        }
    }

    companion object {
        @Volatile private var readyLogged = false

        @Synchronized private fun logReady() {
            if (readyLogged) return
            readyLogged = true
            MoodLog.i("GLASS_LENS_READY api=33")
        }

        internal const val SOURCE = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;
uniform float highlightStrength;
uniform float transparency;

float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        float2 normal = max(cornerCoord, 0.0);
        return sign(coord) * normal / max(length(normal), 0.0001);
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(max(1.0 - x * x, 0.0));
}

half4 vibrant(half4 color) {
    float3 rgb = float3(color.rgb);
    float luma = dot(rgb, float3(0.2126, 0.7152, 0.0722));
    rgb = clamp(mix(float3(luma), rgb, 1.5), 0.0, 1.0);
    return half4(half3(rgb), color.a);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(centeredCoord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    float height = max(refractionHeight, 0.001);
    if (-sd >= height) return vibrant(content.eval(coord));
    sd = min(sd, 0.0);
    float edge = 1.0 - clamp(-sd / height, 0.0, 1.0);
    float d = circleMap(1.0 - -sd / height) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 normal = gradSdRoundedRect(centeredCoord, halfSize, gradRadius)
        + depthEffect * centeredCoord / max(length(centeredCoord), 0.0001);
    float2 grad = normal / max(length(normal), 0.0001);
    float2 refracted = coord + d * grad;
    float2 dispersion = d * grad * chromaticAberration *
        ((centeredCoord.x * centeredCoord.y) / max(halfSize.x * halfSize.y, 0.001));
    half4 center = content.eval(refracted);
    half4 red = content.eval(refracted + dispersion);
    half4 blue = content.eval(refracted - dispersion);
    half4 color = half4(red.r, center.g, blue.b, center.a);
    color = mix(content.eval(coord), color, clamp(transparency, 0.0, 1.0));
    float highlight = pow(edge, 1.7) * highlightStrength * (0.45 + 0.55 * abs(grad.y));
    color.rgb = clamp(color.rgb + half3(highlight, highlight * 0.98, highlight * 0.92), 0.0, 1.0);
    return vibrant(color);
}
"""
    }
}
