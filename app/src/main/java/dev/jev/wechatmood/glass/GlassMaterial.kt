package dev.jev.wechatmood.glass

import kotlin.math.ceil
import kotlin.math.sqrt

/** Resource/Android-free material policy. No preference, content or interaction state lives here. */
internal object GlassMaterial {
    const val SCENE_EDGE = 384
    const val CAPTURE_WIDTH = 480
    const val CAPTURE_HEIGHT = 960
    const val BLUR_SIGMA_DP = 3f
    const val SETTLE_MS = 140L
    const val SAMPLE_BLEED_DP = 24
    const val SURFACE_TINT_ALPHA = .68f
    const val TOP_BAR_TINT_ALPHA = .62f
    const val DIALOG_TINT_ALPHA = .80f

    // Two mirrored cubics per corner. Both curvature and tangent are continuous at
    // their midpoint; curvature reaches zero where each corner meets a straight edge.
    // Two 45° cubic arc segments share a tangent and matching curvature at the join.
    // The seven-decimal controls are a compact G2 approximation to a quarter circle.
    const val SHOULDER = .2652165f
    const val MID_CONTROL_X = .5195704f
    const val MID_CONTROL_Y = .10535684f
    const val MID_X = .70710677f
    const val MID_Y = .29289323f
    const val SECOND_CONTROL_X = .8946432f
    const val SECOND_CONTROL_Y = .4804296f
    const val SIDE_CONTROL = .7347835f

    fun radius(width: Float, height: Float, requested: Float): Float =
        requested.coerceAtLeast(0f).coerceAtMost(minOf(width, height).coerceAtLeast(0f) / 2f)

    fun supportsBlur(api: Int) = api >= 31
    fun supportsRefraction(api: Int) = api >= 33

    data class CaptureSize(val width: Int, val height: Int)

    /** Bound the final texture independently of screen density; never upscale a small source. */
    fun captureSize(width: Float, height: Float): CaptureSize? {
        if (!width.isFinite() || !height.isFinite() || width <= 0f || height <= 0f) return null
        val scale = minOf(1f, CAPTURE_WIDTH / width, CAPTURE_HEIGHT / height)
        return CaptureSize(ceil(width * scale).toInt().coerceIn(1, CAPTURE_WIDTH),
            ceil(height * scale).toInt().coerceIn(1, CAPTURE_HEIGHT))
    }

    fun mix(first: Int, second: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        fun channel(shift: Int) = (((first ushr shift) and 255) * (1f - t) +
            ((second ushr shift) and 255) * t + .5f).toInt().coerceIn(0, 255)
        return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    fun alpha(color: Int, fraction: Float): Int =
        (color and 0xffffff) or (((color ushr 24) * fraction.coerceIn(0f, 1f) + .5f).toInt() shl 24)
}

/** The preview follows the same material mapping as injected surfaces. */
internal object GlassMaterialPreviewPolicy {
    fun tintAlpha(material: dev.jev.wechatmood.core.GlassMaterialSettings): Float =
        GlassTintPolicy.alpha(.8f, material.normalized.backgroundOpacity) *
            GlassTintPolicy.glassVeilScale(material.normalized.transparencyAmount())

    fun glassFraction(material: dev.jev.wechatmood.core.GlassMaterialSettings): Float =
        material.normalized.transparencyAmount()

    /** The preview and injected surfaces consume the same unmodified material values. */
    fun gpuMaterial(material: dev.jev.wechatmood.core.GlassMaterialSettings) = material.normalized
}

/** Drawable shader key; material changes invalidate the key even when the shape stays the same. */
internal class GlassMaterialCacheState {
    data class GradientKey(val color: Int, val hasBackdrop: Boolean, val tintAlpha: Float)
    private var gradientKey: GradientKey? = null

    fun needsGradient(key: GradientKey): Boolean {
        if (gradientKey == key) return false
        gradientKey = key
        return true
    }

    fun invalidate() { gradientKey = null }
}

internal object GlassTintPolicy {
    fun alpha(base: Float, backgroundOpacity: Int, minimum: Float = 0f): Float =
        maxOf(base.coerceIn(0f, 1f) * backgroundOpacity.coerceIn(0, 250) / 100f,
            minimum.coerceIn(0f, 1f)).coerceAtMost(1f)

    /** Transparency controls only the post-lens tint wash; backdrop pixels keep full contrast. */
    fun washAlpha(surfaceAlpha: Float, transparency: Float, override: Float? = null): Float =
        override?.coerceIn(0f, 1f) ?: surfaceAlpha.coerceIn(0f, 1f) * (1f - transparency.coerceIn(0f, 1f))

    fun visibleWashAlpha(requested: Float, backdropExpected: Boolean, hasBackdrop: Boolean): Float =
        if (backdropExpected && !hasBackdrop) 0f else requested.coerceIn(0f, 1f)

    fun highlightAlpha(configured: Float, minimum: Float = 0f): Float =
        maxOf(configured.coerceIn(0f, 1f), minimum.coerceIn(0f, 1f))

    fun glassVeilScale(transparency: Float): Float = 1f - transparency.coerceIn(0f, 1f)
}

/** A small immutable CPU blur pyramid, shared by every surface in a scene. */
internal object GlassBlur {
    data class Level(val width: Int, val height: Int, val pixels: IntArray)

    /** Three box rounds have variance r(r + 1). Convert screen sigma to this level's texels. */
    fun radius(sigmaScreenPx: Float, textureScale: Float): Int {
        require(sigmaScreenPx.isFinite() && sigmaScreenPx >= 0f && textureScale.isFinite() && textureScale > 0f)
        if (sigmaScreenPx == 0f) return 0
        val sigmaTex = sigmaScreenPx.toDouble() * textureScale
        return ceil((sqrt(1.0 + 4.0 * sigmaTex * sigmaTex) - 1.0) / 2.0).toInt().coerceIn(1, 48)
    }

    fun pyramid(pixels: IntArray, width: Int, height: Int, radius: Int): List<Level> =
        pyramid(pixels, width, height) { radius }

    /** Each level is blurred independently, so downsampling never accumulates the previous blur. */
    fun pyramid(pixels: IntArray, width: Int, height: Int, radiusForWidth: (Int) -> Int): List<Level> {
        require(width > 0 && height > 0 && pixels.size == width * height)
        val levels = ArrayList<Level>(3)
        var input = Level(width, height, pixels)
        repeat(3) { level ->
            if (level > 0) input = downsample(input)
            val blurred = input.copy(pixels = input.pixels.copyOf())
            val radius = radiusForWidth(blurred.width).coerceIn(0, 48)
            if (radius > 0) soften(blurred.pixels, blurred.width, blurred.height, radius)
            levels += blurred
        }
        return levels
    }

    /** One-level worker primitive for previews; avoids allocating unused pyramid levels. */
    fun single(pixels: IntArray, width: Int, height: Int, radius: Int): Level {
        require(width > 0 && height > 0 && pixels.size == width * height)
        val result = pixels.copyOf()
        radius.coerceIn(0, 48).takeIf { it > 0 }?.let { soften(result, width, height, it) }
        return Level(width, height, result)
    }

    /** Ceil dimensions include the last row/column of odd-size inputs; edges are clamped. */
    private fun downsample(source: Level): Level {
        val w = (source.width + 1) / 2
        val h = (source.height + 1) / 2
        val pixels = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val x0 = x * 2; val x1 = (x0 + 1).coerceAtMost(source.width - 1)
            val y0 = y * 2; val y1 = (y0 + 1).coerceAtMost(source.height - 1)
            val a = source.pixels[y0 * source.width + x0]
            val b = source.pixels[y0 * source.width + x1]
            val c = source.pixels[y1 * source.width + x0]
            val d = source.pixels[y1 * source.width + x1]
            var color = 0
            for (shift in 0..24 step 8) color = color or
                (((((a ushr shift) and 255) + ((b ushr shift) and 255) +
                    ((c ushr shift) and 255) + ((d ushr shift) and 255) + 2) / 4) shl shift)
            pixels[y * w + x] = color
        }
        return Level(w, h, pixels)
    }

    /** Running channel sums make each horizontal/vertical round O(N), independent of radius. */
    private fun soften(pixels: IntArray, width: Int, height: Int, radius: Int) {
        val scratch = IntArray(pixels.size)
        repeat(3) {
            boxPass(pixels, scratch, width, height, radius, vertical = false)
            boxPass(scratch, pixels, width, height, radius, vertical = true)
        }
    }

    private fun boxPass(source: IntArray, target: IntArray, width: Int, height: Int,
        radius: Int, vertical: Boolean) {
        val length = if (vertical) height else width
        val lines = if (vertical) width else height
        val stride = if (vertical) width else 1
        val taps = radius * 2 + 1
        val rounding = taps / 2
        for (line in 0 until lines) {
            val start = if (vertical) line else line * width
            var a = 0; var r = 0; var g = 0; var b = 0
            for (offset in -radius..radius) {
                val color = source[start + offset.coerceIn(0, length - 1) * stride]
                a += color ushr 24; r += (color ushr 16) and 255
                g += (color ushr 8) and 255; b += color and 255
            }
            for (position in 0 until length) {
                target[start + position * stride] = (((a + rounding) / taps) shl 24) or
                    (((r + rounding) / taps) shl 16) or (((g + rounding) / taps) shl 8) or
                    ((b + rounding) / taps)
                val leaving = source[start + (position - radius).coerceIn(0, length - 1) * stride]
                val entering = source[start + (position + radius + 1).coerceIn(0, length - 1) * stride]
                a += (entering ushr 24) - (leaving ushr 24)
                r += ((entering ushr 16) and 255) - ((leaving ushr 16) and 255)
                g += ((entering ushr 8) and 255) - ((leaving ushr 8) and 255)
                b += (entering and 255) - (leaving and 255)
            }
        }
    }
}
