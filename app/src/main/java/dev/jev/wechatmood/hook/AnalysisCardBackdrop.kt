package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.RuntimeSettings
import dev.jev.wechatmood.core.PanelStyleSettings
import kotlin.math.ceil

/** Android-free surface colors, shared-root capture sizing and crop coordinates. */
internal object AnalysisCardBackdrop {
    const val MAX_CAPTURE_EDGE = 720
    // Start-to-start throttle shared by every card in one root, including during scrolling.
    const val CAPTURE_THROTTLE_MS = 100L
    const val SCROLL_SETTLE_MS = 140L

    data class PixelSize(val width: Int, val height: Int)
    data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float)
    data class Mapping(val scaleX: Float, val scaleY: Float, val translateX: Float, val translateY: Float)

    fun captureSize(width: Int, height: Int, maxEdge: Int = MAX_CAPTURE_EDGE): PixelSize? {
        if (width <= 0 || height <= 0 || maxEdge <= 0) return null
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(width, height))
        return PixelSize(ceil(width * scale).toInt().coerceAtLeast(1),
            ceil(height * scale).toInt().coerceAtLeast(1))
    }

    /** Full-root blurred texture mapped into card-local coordinates, including every nearby pixel. */
    fun cardArea(rootWidth: Int, rootHeight: Int, cardLeft: Int, cardTop: Int,
        cardWidth: Int, cardHeight: Int): Area? {
        if (rootWidth <= 0 || rootHeight <= 0 || cardWidth <= 0 || cardHeight <= 0) return null
        if (cardLeft >= rootWidth || cardTop >= rootHeight || cardLeft + cardWidth <= 0 || cardTop + cardHeight <= 0) return null
        return Area(-cardLeft.toFloat(), -cardTop.toFloat(),
            rootWidth - cardLeft.toFloat(), rootHeight - cardTop.toFloat())
    }

    fun colors(hasSnapshot: Boolean, transparency: Int = 20, dark: Boolean = true): Pair<Int, Int> =
        topColor(hasSnapshot, transparency, dark) to bottomColor(hasSnapshot, transparency, dark)

    fun topColor(hasSnapshot: Boolean, transparency: Int, dark: Boolean): Int =
        (surfaceAlpha(transparency) shl 24) or (if (dark) 0x2B2D34 else 0xEEF1F5)

    fun bottomColor(hasSnapshot: Boolean, transparency: Int, dark: Boolean): Int =
        (surfaceAlpha(transparency) shl 24) or (if (dark) 0x202229 else 0xE3E7ED)

    fun momentsTopColor(hasSnapshot: Boolean, transparency: Int, dark: Boolean): Int =
        (surfaceAlpha(transparency) shl 24) or (if (dark) 0x20312B else 0xFCFEFC)

    fun momentsBottomColor(hasSnapshot: Boolean, transparency: Int, dark: Boolean): Int =
        (surfaceAlpha(transparency) shl 24) or (if (dark) 0x192A24 else 0xEAF4EF)

    fun momentsStrokeColor(dark: Boolean): Int = if (dark) 0xAA8CD7C0.toInt() else 0xAAD1DDD5.toInt()

    fun drawsBackdrop(hasSnapshot: Boolean, blur: Int): Boolean = hasSnapshot && blur.coerceIn(0, 100) > 0

    /** Existing local-snapshot mapping remains available to the canvas fallback. */
    fun mapping(imageWidth: Int, imageHeight: Int, left: Float, top: Float,
        areaWidth: Float, areaHeight: Float): Mapping? {
        if (imageWidth <= 0 || imageHeight <= 0 || !left.isFinite() || !top.isFinite() ||
            !areaWidth.isFinite() || !areaHeight.isFinite() || areaWidth <= 0f || areaHeight <= 0f) return null
        return Mapping(areaWidth / imageWidth, areaHeight / imageHeight, left, top)
    }

    fun followOffset(mapping: Mapping, deltaX: Float, deltaY: Float): Mapping =
        mapping.copy(translateX = mapping.translateX - deltaX, translateY = mapping.translateY - deltaY)

    private fun surfaceAlpha(transparency: Int): Int =
        ((PanelStyleSettings(transparency = transparency).surfaceAlpha * 255f) + .5f).toInt().coerceIn(0, 255)
}

/** Primitive cache keys avoid allocating keys or colors on the drawing path. */
internal class AnalysisCardDrawingCache<T : Any>(private val createGradient: (Float, Int, Int) -> T) {
    private var gradient: T? = null
    private var gradientHeight = Float.NaN
    private var gradientTop = 0
    private var gradientBottom = 0

    fun gradient(height: Float, hasSnapshot: Boolean, transparency: Int, dark: Boolean, momentsSurface: Boolean = false): T {
        val top = if (momentsSurface) AnalysisCardBackdrop.momentsTopColor(hasSnapshot, transparency, dark)
            else AnalysisCardBackdrop.topColor(hasSnapshot, transparency, dark)
        val bottom = if (momentsSurface) AnalysisCardBackdrop.momentsBottomColor(hasSnapshot, transparency, dark)
            else AnalysisCardBackdrop.bottomColor(hasSnapshot, transparency, dark)
        if (gradient == null || height != gradientHeight || top != gradientTop || bottom != gradientBottom) {
            gradient = createGradient(height, top, bottom)
            gradientHeight = height; gradientTop = top; gradientBottom = bottom
        }
        return requireNotNull(gradient)
    }
}

/** Palette settings stay independent from material tint and backdrop capture cadence. */
internal class AnalysisCardSurfaceState {
    var palette = CardPalette.DEFAULT
        private set

    fun readSettings(current: RuntimeSettings?): Boolean =
        current?.let { updatePalette(it.cardPalette) } ?: false

    fun updatePalette(value: CardPalette): Boolean {
        if (value == palette) return false
        palette = value
        return true
    }
}
