// Rounded-rect lens adapted from Aura zi2.RefractionWithDispersion (GPL-3.0-only).
package dev.jev.wechatmood.glass

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.MoodLog
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Aura's SDF lens. API 33 uses the original AGSL; older/software paths use the same CPU math. */
internal class GlassLensShader {
    private var program: Api33? = null
    private var failed = false
    private var cpuSource: Bitmap? = null
    private var cpuArea = RectF()
    private var cpuWidth = 0
    private var cpuHeight = 0
    private var cpuTargetWidth = 0f
    private var cpuTargetHeight = 0f
    private var cpuRadius = 0f
    private var cpuDensity = 0f
    private var cpuPress = 0f
    private var cpuMaterial: GlassMaterialSettings? = null
    private var cpuBitmap: Bitmap? = null

    fun shader(canvas: Canvas, texture: Shader, w: Float, h: Float, radius: Float, density: Float,
        material: GlassMaterialSettings = GlassMaterialSettings.DEFAULT, pressProgress: Float = 0f): Shader? {
        if (!canvas.isHardwareAccelerated || failed || !GlassMaterial.supportsRefraction(Build.VERSION.SDK_INT) ||
            !w.isFinite() || !h.isFinite() || w <= 0f || h <= 0f ||
            !radius.isFinite() || !density.isFinite() || density <= 0f) return null
        return runCatching {
            val cached = program ?: Api33().also { program = it }
            cached.shader(texture, w, h, GlassMaterial.radius(w, h, radius), density,
                material.normalized, pressProgress.coerceIn(0f, 1f))
        }.getOrElse { error -> disable(error); null }
    }

    /** A BitmapShader local-matrix change also changes its native input, even at the same identity. */
    fun invalidateInput() { program?.input = null; clearCpuCache() }

    /** Never retry a rejected AGSL program on every host frame. CPU remains available. */
    fun disable(reason: Throwable) {
        if (failed) return
        failed = true
        program = null
        MoodLog.w("GLASS_LENS_DISABLED reason=${reason.javaClass.simpleName}: ${reason.message}")
    }

    fun release() { program = null; clearCpuCache() }

    fun draw(canvas: Canvas, bounds: RectF, paint: Paint, texture: Shader, source: Bitmap,
        sourceArea: RectF, radius: Float, density: Float,
        material: GlassMaterialSettings = GlassMaterialSettings.DEFAULT, pressProgress: Float = 0f): Boolean {
        if (source.isRecycled || source.width <= 0 || source.height <= 0 || bounds.width() <= 0f ||
            bounds.height() <= 0f || !density.isFinite() || density <= 0f) return false
        if (canvas.isHardwareAccelerated && GlassMaterial.supportsRefraction(Build.VERSION.SDK_INT)) {
            val effect = shader(canvas, texture, bounds.width(), bounds.height(), radius, density, material, pressProgress)
            if (effect != null) {
                try {
                    paint.shader = effect
                    canvas.drawRect(bounds, paint)
                    if (!readyLogged) logReady("api=33 backend=agsl")
                    paint.shader = null
                    return true
                } catch (error: Exception) { disable(error) }
                catch (error: LinkageError) { disable(error) }
                catch (error: OutOfMemoryError) { disable(error) }
            }
        }
        // Software Canvas is allowed to show the prepared, already-blurred backdrop, but it
        // must never compile RuntimeShader or run the seven-sample CPU lens on the UI thread.
        paint.shader = texture
        canvas.drawRect(bounds, paint)
        paint.shader = null
        return true
    }

    private fun drawCpu(canvas: Canvas, bounds: RectF, paint: Paint, source: Bitmap,
        sourceArea: RectF, radius: Float, density: Float, material: GlassMaterialSettings,
        pressProgress: Float): Boolean {
        return try {
            val image = cpuBitmap(source, sourceArea, ceil(bounds.width()).toInt(), ceil(bounds.height()).toInt(),
                bounds.width(), bounds.height(), radius, density, material.normalized,
                pressProgress.coerceIn(0f, 1f)) ?: return false
            paint.shader = null
            canvas.drawBitmap(image, null, bounds, paint)
            if (!cpuReadyLogged) logCpuReady()
            true
        } catch (error: Exception) { disable(error); false }
        catch (error: LinkageError) { disable(error); false }
        catch (error: OutOfMemoryError) { disable(error); false }
        finally { paint.shader = null }
    }

    private fun cpuBitmap(source: Bitmap, area: RectF, width: Int, height: Int,
        targetWidth: Float, targetHeight: Float, radius: Float, density: Float,
        material: GlassMaterialSettings, pressProgress: Float): Bitmap? {
        if (width <= 0 || height <= 0 || area.width() <= 0f || area.height() <= 0f) return null
        val effectiveRadius = GlassMaterial.radius(targetWidth, targetHeight, radius)
        val same = cpuSource === source && cpuArea == area && cpuWidth == width && cpuHeight == height &&
            cpuTargetWidth == targetWidth && cpuTargetHeight == targetHeight && cpuRadius == effectiveRadius &&
            cpuDensity == density && cpuPress == pressProgress && cpuMaterial == material
        if (same) return cpuBitmap
        clearCpuCache()
        val value = material.normalized
        val heightPx = value.refractionHeightPx(density, pressProgress)
        val amountPx = -value.refractionAmountPx(density, pressProgress)
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val input = IntArray(source.width * source.height)
            source.getPixels(input, 0, source.width, 0, 0, source.width, source.height)
            val outputPixels = IntArray(width * height)
            val halfWidth = targetWidth * .5f
            val halfHeight = targetHeight * .5f
            val scaleX = source.width / area.width()
            val scaleY = source.height / area.height()
            val grad = FloatArray(2)
            for (y in 0 until height) for (x in 0 until width) {
                val px = (x + .5f) * targetWidth / width
                val py = (y + .5f) * targetHeight / height
                val centeredX = px - halfWidth
                val centeredY = py - halfHeight
                val signed = sdRoundedRect(centeredX, centeredY, halfWidth, halfHeight, effectiveRadius)
                val original = sample(input, source.width, source.height,
                    (px - area.left) * scaleX - .5f, (py - area.top) * scaleY - .5f)
                if (heightPx <= 0f || amountPx == 0f || -signed >= heightPx) {
                    outputPixels[y * width + x] = original
                    continue
                }
                val clippedSd = min(signed, 0f)
                val edge = 1f - -clippedSd / heightPx
                val distance = (1f - sqrt(1f - edge * edge)) * amountPx
                val gradRadius = min(effectiveRadius * 1.5f, min(halfWidth, halfHeight))
                gradient(centeredX, centeredY, halfWidth, halfHeight, gradRadius, grad)
                val gradX = grad[0]
                val gradY = grad[1]
                val refractedX = px + distance * gradX
                val refractedY = py + distance * gradY
                val dispersionIntensity = if (value.dispersion)
                    centeredX * centeredY / (halfWidth * halfHeight) else 0f
                val dispersedX = distance * gradX * dispersionIntensity
                val dispersedY = distance * gradY * dispersionIntensity
                val result = if (!value.dispersion) sample(input, source.width, source.height,
                    (refractedX - area.left) * scaleX - .5f, (refractedY - area.top) * scaleY - .5f) else {
                    val red = sample(input, source.width, source.height,
                        (refractedX + dispersedX - area.left) * scaleX - .5f,
                        (refractedY + dispersedY - area.top) * scaleY - .5f)
                    val orange = sample(input, source.width, source.height,
                        (refractedX + dispersedX * (2f / 3f) - area.left) * scaleX - .5f,
                        (refractedY + dispersedY * (2f / 3f) - area.top) * scaleY - .5f)
                    val yellow = sample(input, source.width, source.height,
                        (refractedX + dispersedX / 3f - area.left) * scaleX - .5f,
                        (refractedY + dispersedY / 3f - area.top) * scaleY - .5f)
                    val green = sample(input, source.width, source.height,
                        (refractedX - area.left) * scaleX - .5f, (refractedY - area.top) * scaleY - .5f)
                    val cyan = sample(input, source.width, source.height,
                        (refractedX - dispersedX / 3f - area.left) * scaleX - .5f,
                        (refractedY - dispersedY / 3f - area.top) * scaleY - .5f)
                    val blue = sample(input, source.width, source.height,
                        (refractedX - dispersedX * (2f / 3f) - area.left) * scaleX - .5f,
                        (refractedY - dispersedY * (2f / 3f) - area.top) * scaleY - .5f)
                    val purple = sample(input, source.width, source.height,
                        (refractedX - dispersedX - area.left) * scaleX - .5f,
                        (refractedY - dispersedY - area.top) * scaleY - .5f)
                    val r = component(red, 16) / 3.5f + component(orange, 16) / 3.5f +
                        component(yellow, 16) / 3.5f + component(purple, 16) / 7f
                    val g = component(orange, 8) / 7f + component(yellow, 8) / 3.5f +
                        component(green, 8) / 3.5f + component(cyan, 8) / 3.5f
                    val b = component(cyan, 0) / 3f + component(blue, 0) / 3f + component(purple, 0) / 3f
                    val a = (component(red, 24) + component(orange, 24) + component(yellow, 24) +
                        component(green, 24) + component(cyan, 24) + component(blue, 24) + component(purple, 24)) / 7f
                    argb(a, r, g, b)
                }
                outputPixels[y * width + x] = result
            }
            output.setPixels(outputPixels, 0, width, 0, 0, width, height)
            cpuSource = source
            cpuArea = RectF(area)
            cpuWidth = width; cpuHeight = height; cpuRadius = effectiveRadius; cpuDensity = density
            cpuTargetWidth = targetWidth; cpuTargetHeight = targetHeight
            cpuPress = pressProgress; cpuMaterial = value; cpuBitmap = output
            return output
        } catch (error: Throwable) {
            output.recycle()
            throw error
        }
    }

    private fun clearCpuCache() {
        cpuBitmap?.takeUnless { it.isRecycled }?.recycle()
        cpuBitmap = null; cpuSource = null; cpuArea = RectF(); cpuWidth = 0; cpuHeight = 0
        cpuTargetWidth = 0f; cpuTargetHeight = 0f
        cpuRadius = 0f; cpuDensity = 0f; cpuPress = 0f; cpuMaterial = null
    }

    private fun sdRoundedRect(x: Float, y: Float, halfWidth: Float, halfHeight: Float, radius: Float): Float {
        val cornerX = kotlin.math.abs(x) - (halfWidth - radius)
        val cornerY = kotlin.math.abs(y) - (halfHeight - radius)
        val outsideX = max(cornerX, 0f); val outsideY = max(cornerY, 0f)
        return sqrt(outsideX * outsideX + outsideY * outsideY) - radius +
            min(max(cornerX, cornerY), 0f)
    }

    private fun gradient(x: Float, y: Float, halfWidth: Float, halfHeight: Float, radius: Float, out: FloatArray) {
        val cornerX = kotlin.math.abs(x) - (halfWidth - radius)
        val cornerY = kotlin.math.abs(y) - (halfHeight - radius)
        val gx: Float
        val gy: Float
        if (cornerX >= 0f || cornerY >= 0f) {
            val nx = max(cornerX, 0f); val ny = max(cornerY, 0f)
            val length = sqrt(nx * nx + ny * ny)
            if (length == 0f) { out[0] = 0f; out[1] = 0f; return }
            gx = (if (x < 0f) -1f else 1f) * nx / length
            gy = (if (y < 0f) -1f else 1f) * ny / length
        } else {
            val gradX = if (cornerX >= cornerY) 1f else 0f
            gx = (if (x < 0f) -1f else 1f) * gradX
            gy = (if (y < 0f) -1f else 1f) * (1f - gradX)
        }
        val length = sqrt(gx * gx + gy * gy)
        if (length == 0f) { out[0] = 0f; out[1] = 0f }
        else { out[0] = gx / length; out[1] = gy / length }
    }

    private fun sample(pixels: IntArray, width: Int, height: Int, x: Float, y: Float): Int {
        val sx = x.coerceIn(0f, width - 1f); val sy = y.coerceIn(0f, height - 1f)
        val x0 = sx.toInt(); val y0 = sy.toInt()
        val x1 = min(x0 + 1, width - 1); val y1 = min(y0 + 1, height - 1)
        val fx = sx - x0; val fy = sy - y0
        val c00 = pixels[y0 * width + x0]; val c10 = pixels[y0 * width + x1]
        val c01 = pixels[y1 * width + x0]; val c11 = pixels[y1 * width + x1]
        return (sampleChannel(c00, c10, c01, c11, 24, fx, fy) shl 24) or
            (sampleChannel(c00, c10, c01, c11, 16, fx, fy) shl 16) or
            (sampleChannel(c00, c10, c01, c11, 8, fx, fy) shl 8) or
            sampleChannel(c00, c10, c01, c11, 0, fx, fy)
    }

    private fun component(color: Int, shift: Int) = (color ushr shift) and 0xff
    private fun sampleChannel(c00: Int, c10: Int, c01: Int, c11: Int,
        shift: Int, fx: Float, fy: Float): Int {
        val top = component(c00, shift) * (1f - fx) + component(c10, shift) * fx
        val bottom = component(c01, shift) * (1f - fx) + component(c11, shift) * fx
        return (top * (1f - fy) + bottom * fy + .5f).toInt().coerceIn(0, 255)
    }
    private fun argb(a: Float, r: Float, g: Float, b: Float) =
        (a.toInt().coerceIn(0, 255) shl 24) or (r.toInt().coerceIn(0, 255) shl 16) or
            (g.toInt().coerceIn(0, 255) shl 8) or b.toInt().coerceIn(0, 255)

    @TargetApi(33)
    private class Api33 {
        private val shader = RuntimeShader(SOURCE)
        var input: Shader? = null
        private var width = Float.NaN
        private var height = Float.NaN
        private var lastRadius = Float.NaN
        private var lastDensity = Float.NaN
        private var lastMaterial = FloatArray(0)
        private var lastUniformLogAt = -500L

        init {
            shader.setFloatUniform("offset", 0f, 0f)
            shader.setFloatUniform("depthEffect", 0f)
        }

        fun shader(texture: Shader, w: Float, h: Float, radius: Float, density: Float,
            material: GlassMaterialSettings, pressProgress: Float): Shader {
            if (input !== texture) { shader.setInputShader("content", texture); input = texture }
            if (w != width || h != height) {
                shader.setFloatUniform("size", w, h)
                width = w; height = h
            }
            if (radius != lastRadius) {
                shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
                lastRadius = radius
            }
            val values = floatArrayOf(
                material.refractionHeightPx(density, pressProgress),
                material.refractionAmountPx(density, pressProgress), material.chromaticAberration(),
            )
            if (density != lastDensity || !values.contentEquals(lastMaterial)) {
                shader.setFloatUniform("refractionHeight", values[0])
                shader.setFloatUniform("refractionAmount", -values[1])
                shader.setFloatUniform("chromaticAberration", values[2])
                lastDensity = density
                lastMaterial = values
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastUniformLogAt >= UNIFORM_LOG_INTERVAL_MS) {
                    lastUniformLogAt = now
                    MoodLog.d("GLASS_LENS_UNIFORMS h=${values[0]} a=${-values[1]} " +
                        "chroma=${values[2]} density=$density press=$pressProgress")
                }
            }
            return shader
        }
    }

    companion object {
        @Volatile private var readyLogged = false
        @Volatile private var cpuReadyLogged = false
        private const val UNIFORM_LOG_INTERVAL_MS = 500L

        @Synchronized private fun logReady(reason: String) {
            if (readyLogged) return
            readyLogged = true
            MoodLog.i("GLASS_LENS_READY $reason")
        }

        @Synchronized private fun logCpuReady() {
            if (cpuReadyLogged) return
            cpuReadyLogged = true
            MoodLog.i("GLASS_LENS_CPU_READY backend=sdf-seven-sample")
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
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) return content.eval(coord);
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius)
        + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    if (chromaticAberration <= 0.0) return content.eval(refractedCoord);
    float dispersionIntensity = chromaticAberration
        * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;

    half4 color = half4(0.0);

    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5;
    color.a += red.a / 7.0;

    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5;
    color.g += orange.g / 7.0;
    color.a += orange.a / 7.0;

    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5;
    color.g += yellow.g / 3.5;
    color.a += yellow.a / 7.0;

    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5;
    color.a += green.a / 7.0;

    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5;
    color.b += cyan.b / 3.0;
    color.a += cyan.a / 7.0;

    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0;
    color.a += blue.a / 7.0;

    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0;
    color.b += purple.b / 3.0;
    color.a += purple.a / 7.0;

    return color;
}
"""
    }
}
