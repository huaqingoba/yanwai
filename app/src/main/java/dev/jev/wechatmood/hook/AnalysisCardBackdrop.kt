package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.CardOpacity
import dev.jev.wechatmood.core.CardPalette
import dev.jev.wechatmood.core.RuntimeSettings

/** Android-free surface colors and local snapshot mapping, shared with offline tests. */
internal object AnalysisCardBackdrop {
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

    data class Mapping(val scaleX: Float, val scaleY: Float, val translateX: Float, val translateY: Float)

    /** The capture already covers this card + bleed. Preserve its local area, including clipped edges. */
    fun mapping(imageWidth: Int, imageHeight: Int, left: Float, top: Float,
        areaWidth: Float, areaHeight: Float): Mapping? {
        if (imageWidth <= 0 || imageHeight <= 0 || !left.isFinite() || !top.isFinite() ||
            !areaWidth.isFinite() || !areaHeight.isFinite() || areaWidth <= 0f || areaHeight <= 0f) return null
        return Mapping(areaWidth / imageWidth, areaHeight / imageHeight, left, top)
    }
}

/** Primitive cache keys avoid allocating keys or colors on the drawing path. */
internal class AnalysisCardDrawingCache<T : Any>(private val createGradient: (Float, Int, Int) -> T) {
    private var gradient: T? = null
    private var gradientHeight = Float.NaN
    private var gradientTop = 0
    private var gradientBottom = 0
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

}

/** Appearance updates invalidate only tint/text; live capture owns its separate cadence. */
internal class AnalysisCardSurfaceState {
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
