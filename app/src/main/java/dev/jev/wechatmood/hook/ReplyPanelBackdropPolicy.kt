package dev.jev.wechatmood.hook

import dev.jev.wechatmood.core.PanelStyleSettings
import kotlin.math.roundToInt

/** Screen/texture math shared by the drawer and its offline tests; no Android runtime required. */
internal object ReplyPanelBackdropPolicy {
    const val BACKDROP_MAX_EDGE = 720
    const val CORNER_RADIUS_DP = 24
    const val CAPTURE_RETRIES = 2

    fun tintAlpha(style: PanelStyleSettings): Float = style.surfaceAlpha
    fun blurSigmaPx(style: PanelStyleSettings, density: Float): Float = style.blurSigmaDp * density

    fun captureSize(decorW: Int, decorH: Int): Pair<Int, Int> {
        if (decorW <= 0 || decorH <= 0) return 0 to 0
        val scale = minOf(1.0, BACKDROP_MAX_EDGE.toDouble() / maxOf(decorW, decorH))
        return (decorW * scale).roundToInt().coerceIn(1, BACKDROP_MAX_EDGE) to
            (decorH * scale).roundToInt().coerceIn(1, BACKDROP_MAX_EDGE)
    }

    /** Positive crop offset in texture pixels. Drawing translates by -offset / scale. */
    fun offsetForPanel(decorLocationOnScreen: Pair<Int, Int>, panelLocationOnScreen: Pair<Int, Int>,
        scale: Float, scaleY: Float = scale): Pair<Float, Float> =
        (panelLocationOnScreen.first - decorLocationOnScreen.first) * scale to
            (panelLocationOnScreen.second - decorLocationOnScreen.second) * scaleY

    fun hasUsableContent(pixels: IntArray): Boolean =
        pixels.any { (it ushr 24) != 0 && (it and 0x00FFFFFF) != 0 }
}

/** One blur at a time; superseded styles/roots and detached drawers cannot publish a stale frame. */
internal class ReplyPanelBackdropState {
    data class Request(val revision: Long, val sigmaPx: Float)
    private var revision = 0L
    private var sigmaPx = 0f
    private var closed = false
    private var inFlight: Request? = null
    private var rendered: Request? = null
    private var failed: Request? = null

    fun style(sigmaPx: Float) { this.sigmaPx = sigmaPx }
    fun captured() { revision++ }
    private fun current() = Request(revision, sigmaPx)

    fun begin(): Request? {
        if (closed || revision == 0L || inFlight != null) return null
        return current().takeUnless { it == rendered || it == failed }?.also { inFlight = it }
    }

    fun complete(request: Request, succeeded: Boolean): Boolean {
        if (inFlight != request) return false
        inFlight = null
        if (closed || request != current()) return false
        if (succeeded) rendered = request else failed = request
        return succeeded
    }

    fun close() { closed = true }
}
