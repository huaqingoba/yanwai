package dev.jev.wechatmood.glass

/** Resource/Android-free material policy. No preference, content or interaction state lives here. */
internal object GlassMaterial {
    const val SCENE_EDGE = 192
    const val CAPTURE_EDGE = 192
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

    fun mix(first: Int, second: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        fun channel(shift: Int) = (((first ushr shift) and 255) * (1f - t) +
            ((second ushr shift) and 255) * t + .5f).toInt().coerceIn(0, 255)
        return (channel(24) shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    fun alpha(color: Int, fraction: Float): Int =
        (color and 0xffffff) or (((color ushr 24) * fraction.coerceIn(0f, 1f) + .5f).toInt() shl 24)
}

/** A small immutable CPU blur pyramid, shared by every surface in a scene. */
internal object GlassBlur {
    data class Level(val width: Int, val height: Int, val pixels: IntArray)

    fun pyramid(pixels: IntArray, width: Int, height: Int): List<Level> {
        require(width > 0 && height > 0 && pixels.size == width * height)
        val levels = ArrayList<Level>(3)
        var current = Level(width, height, pixels.copyOf())
        repeat(3) { level ->
            if (level > 0) current = downsample(current)
            soften(current.pixels, current.width, current.height)
            levels += current
        }
        return levels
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

    /** Three separable radius-one box passes; work is bounded by the captured region. */
    private fun soften(pixels: IntArray, width: Int, height: Int) {
        val scratch = IntArray(pixels.size)
        repeat(3) {
            for (vertical in 0..1) {
                val source = if (vertical == 0) pixels else scratch
                val target = if (vertical == 0) scratch else pixels
                for (y in 0 until height) for (x in 0 until width) {
                    var a = 0; var r = 0; var g = 0; var b = 0
                    for (offset in -1..1) {
                        val xx = if (vertical == 1) x else (x + offset).coerceIn(0, width - 1)
                        val yy = if (vertical == 1) (y + offset).coerceIn(0, height - 1) else y
                        val c = source[yy * width + xx]
                        a += c ushr 24; r += (c ushr 16) and 255
                        g += (c ushr 8) and 255; b += c and 255
                    }
                    target[y * width + x] = ((a / 3) shl 24) or ((r / 3) shl 16) or
                        ((g / 3) shl 8) or (b / 3)
                }
            }
        }
    }
}
