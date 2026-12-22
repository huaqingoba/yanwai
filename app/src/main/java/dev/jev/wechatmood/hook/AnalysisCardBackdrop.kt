package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardOpacity
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.RuntimeSettings

/** Android-free surface and snapshot policy, shared by the host renderer and offline tests. */
internal object AnalysisCardBackdrop {
    val opaqueTop = 0xFF2B2D34.toInt()
    val opaqueBottom = 0xFF202229.toInt()
    const val BLUR_RADIUS = 3
    const val BLUR_PASSES = 2
    const val DOWNSAMPLE = 12
    const val MAX_WIDTH = 160
    const val MAX_HEIGHT = 280

    fun colors(hasSnapshot: Boolean, opacity: Int = CardOpacity.DEFAULT, dark: Boolean = true): Pair<Int, Int> {
        return topColor(hasSnapshot, opacity, dark) to bottomColor(hasSnapshot, opacity, dark)
    }

    fun topColor(hasSnapshot: Boolean, opacity: Int, dark: Boolean): Int =
        (CardOpacity.alpha(tintOpacity(hasSnapshot, opacity)) shl 24) or
            (if (dark) 0x2B2D34 else 0xEEF1F5)

    fun bottomColor(hasSnapshot: Boolean, opacity: Int, dark: Boolean): Int =
        (CardOpacity.alpha(tintOpacity(hasSnapshot, opacity)) shl 24) or
            (if (dark) 0x202229 else 0xE3E7ED)

    /** Explicit 0% stays transparent even before capture; other missing frames keep the readable fallback. */
    private fun tintOpacity(hasSnapshot: Boolean, opacity: Int): Int =
        if (hasSnapshot || CardOpacity.normalize(opacity) == 0) opacity else CardOpacity.MAX

    /** Higher separation is scoped to Moments cards; chat keeps the established card palette. */
    fun momentsTopColor(hasSnapshot: Boolean, opacity: Int, dark: Boolean): Int =
        (CardOpacity.alpha(opacity) shl 24) or
            (if (dark) 0x20312B else 0xFCFEFC)

    fun momentsBottomColor(hasSnapshot: Boolean, opacity: Int, dark: Boolean): Int =
        (CardOpacity.alpha(opacity) shl 24) or
            (if (dark) 0x192A24 else 0xEAF4EF)

    fun momentsStrokeColor(dark: Boolean): Int = if (dark) 0xAA8CD7C0.toInt() else 0xAAD1DDD5.toInt()

    fun drawsBackdrop(hasSnapshot: Boolean, opacity: Int): Boolean =
        hasSnapshot && CardOpacity.normalize(opacity) < CardOpacity.MAX

    data class CenterCrop(val scale: Float, val translateX: Float, val translateY: Float)

    /** One scale for both axes fills the target, clipping excess source pixels equally on each side. */
    fun centerCrop(sourceWidth: Int, sourceHeight: Int, width: Float, height: Float): CenterCrop? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || width <= 0f || height <= 0f) return null
        val scale = maxOf(width / sourceWidth, height / sourceHeight)
        return CenterCrop(scale, (width - sourceWidth * scale) / 2f, (height - sourceHeight * scale) / 2f)
    }

    /** Two horizontal/vertical box-blur rounds on an already downsampled ARGB image. */
    fun soften(pixels: IntArray, width: Int, height: Int) {
        require(width > 0 && height > 0 && pixels.size == width * height)
        val output = IntArray(pixels.size)
        val taps = BLUR_RADIUS * 2 + 1
        repeat(BLUR_PASSES) {
            for (vertical in listOf(false, true)) {
                val input = if (vertical) output else pixels
                val target = if (vertical) pixels else output
                for (y in 0 until height) for (x in 0 until width) {
                    var a = 0; var r = 0; var g = 0; var b = 0
                    for (offset in -BLUR_RADIUS..BLUR_RADIUS) {
                        val xx = if (vertical) x else (x + offset).coerceIn(0, width - 1)
                        val yy = if (vertical) (y + offset).coerceIn(0, height - 1) else y
                        val color = input[yy * width + xx]
                        a += color ushr 24; r += (color ushr 16) and 255
                        g += (color ushr 8) and 255; b += color and 255
                    }
                    target[y * width + x] = ((a / taps) shl 24) or ((r / taps) shl 16) or
                        ((g / taps) shl 8) or (b / taps)
                }
            }
        }
    }
}

/** Primitive cache keys avoid allocating keys or colors on the drawing path. */
internal class AnalysisCardDrawingCache<T : Any>(private val createGradient: (Float, Int, Int) -> T) {
    private var gradient: T? = null
    private var gradientHeight = Float.NaN
    private var gradientTop = 0
    private var gradientBottom = 0
    private var sourceWidth = -1
    private var sourceHeight = -1
    private var targetWidth = Float.NaN
    private var targetHeight = Float.NaN
    private var crop: AnalysisCardBackdrop.CenterCrop? = null

    fun gradient(height: Float, hasSnapshot: Boolean, opacity: Int, dark: Boolean, momentsSurface: Boolean = false): T {
        val top = if (momentsSurface) AnalysisCardBackdrop.momentsTopColor(hasSnapshot, opacity, dark)
            else AnalysisCardBackdrop.topColor(hasSnapshot, opacity, dark)
        val bottom = if (momentsSurface) AnalysisCardBackdrop.momentsBottomColor(hasSnapshot, opacity, dark)
            else AnalysisCardBackdrop.bottomColor(hasSnapshot, opacity, dark)
        if (gradient == null || height != gradientHeight || top != gradientTop || bottom != gradientBottom) {
            gradient = createGradient(height, top, bottom)
            gradientHeight = height; gradientTop = top; gradientBottom = bottom
        }
        return requireNotNull(gradient)
    }

    fun crop(sourceWidth: Int, sourceHeight: Int, width: Float, height: Float): AnalysisCardBackdrop.CenterCrop? {
        if (this.sourceWidth != sourceWidth || this.sourceHeight != sourceHeight ||
            targetWidth != width || targetHeight != height) {
            crop = AnalysisCardBackdrop.centerCrop(sourceWidth, sourceHeight, width, height)
            this.sourceWidth = sourceWidth; this.sourceHeight = sourceHeight
            targetWidth = width; targetHeight = height
        }
        return crop
    }
}

/** A zero-size pending card sleeps until layout/attachment makes a capture possible. */
internal class AnalysisCardCaptureSchedule {
    private var scheduled = false
    fun request(ready: Boolean): Boolean {
        if (!ready || scheduled) return false
        scheduled = true
        return true
    }
    fun frame() { scheduled = false }
    fun stop() { scheduled = false }
}

/** Opacity invalidates only the tint; the frozen snapshot has its own unchanged lifecycle. */
internal class AnalysisCardSurfaceState {
    val snapshotState = AnalysisCardSnapshotState()
    var opacity = CardOpacity.DEFAULT
        private set
    var palette = CardPalette.DEFAULT
        private set

    /** A single shared snapshot wins over per-view state; missing settings preserve the fallback. */
    fun readSettings(current: RuntimeSettings?): Boolean {
        if (current == null) return false
        updateOpacity(current.cardOpacity)
        return updatePalette(current.cardPalette)
    }

    fun updateOpacity(value: Int): Boolean {
        val next = CardOpacity.normalize(value)
        if (next == opacity) return false
        opacity = next
        return true
    }

    fun updatePalette(value: CardPalette): Boolean {
        if (value == palette) return false
        palette = value
        return true
    }
}

/** Attach and the first ENTER coalesce. Detaching/rebinding during scrolling keeps the snapshot. */
internal class AnalysisCardSnapshotState {
    private var attached = false
    private var pending = true
    val needsCapture get() = attached && pending

    fun attach() { attached = true }
    fun detach() { attached = false }
    fun render(change: AnalysisCardMotion.Change) {
        if (change == AnalysisCardMotion.Change.ENTER) refresh()
    }
    fun refresh() { pending = true }
    fun consume(): Boolean {
        if (!needsCapture) return false
        pending = false // Failures settle too; only a new ENTER/explicit refresh may retry.
        return true
    }
}

/** Frame identity is only for sharing explicit requests, never an elapsed-time refresh trigger. */
internal class AnalysisCardFrameCache<T> {
    private var lastCapture: Long? = null
    private var cached: T? = null

    fun capture(frame: Long, capture: () -> T?): T? {
        if (lastCapture != frame) {
            cached = capture()
            lastCapture = frame
        }
        return cached
    }
}
