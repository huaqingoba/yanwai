package dev.jev.wechatmood.report

import java.io.IOException
import kotlin.math.ceil

internal enum class ReportSaveFormat(val label: String) {
    HTML("保存网页（HTML）"), IMAGE("保存图片");
}

internal data class ReportImageSize(val width: Int, val height: Long) {
    init { require(width > 0 && height > 0) { "报告尚未完成渲染，请稍后再试" } }

    companion object {
        /** WebView width is already in device pixels; its CSS content height needs its current scale. */
        fun fromWebView(width: Int, contentHeight: Int, scale: Float): ReportImageSize {
            require(contentHeight > 0 && scale.isFinite() && scale > 0) { "报告尚未完成渲染，请稍后再试" }
            return ReportImageSize(width, ceil(contentHeight.toDouble() * scale).toLong())
        }
    }
}

internal enum class ReportImageColor(val bytesPerPixel: Int) { ARGB_8888(4), RGB_565(2) }

internal data class ReportImageAttempt(val width: Int, val height: Int, val scale: Double,
    val color: ReportImageColor) {
    val bytes: Long get() = width.toLong() * height * color.bytesPerPixel
}

/** Every attempt contains the whole document. Only resolution/color depth can change. */
internal object ReportImagePlan {
    const val MAX_BITMAP_BYTES = 128L * 1024 * 1024
    const val TOO_LONG = "报告过长，无法生成单张图片"

    fun memoryBudget(maxHeap: Long, usedHeap: Long): Long = minOf(
        MAX_BITMAP_BYTES, maxHeap / 4, (maxHeap - usedHeap).coerceAtLeast(0) / 2)

    fun attempts(size: ReportImageSize, budget: Long): Sequence<ReportImageAttempt> = sequence {
        val minimumScale = 1.0 / minOf(size.width.toLong(), size.height)
        var scale = 1.0
        while (true) {
            val width = ceil(size.width * scale).toLong()
            val height = ceil(size.height * scale).toLong()
            val colors = if (scale == 1.0) ReportImageColor.entries else listOf(ReportImageColor.RGB_565)
            for (color in colors) {
                // Check before multiplication/conversion: a long report must never wrap into a short bitmap.
                if (width in 1..Int.MAX_VALUE.toLong() && height in 1..Int.MAX_VALUE.toLong() &&
                    width * height <= budget.coerceAtLeast(0) / color.bytesPerPixel) {
                    yield(ReportImageAttempt(width.toInt(), height.toInt(), scale, color))
                }
            }
            if (scale <= minimumScale) break
            scale = maxOf(minimumScale, when (scale) { 1.0 -> 0.75; 0.75 -> 0.5; else -> scale / 2 })
        }
    }

    fun <T> allocate(size: ReportImageSize, budget: Long, create: (ReportImageAttempt) -> T): T {
        for (attempt in attempts(size, budget)) {
            try { return create(attempt) }
            catch (_: OutOfMemoryError) { /* Retry the full page at the next color depth/resolution. */ }
            catch (_: IllegalArgumentException) { /* Bitmap/Canvas dimensions can have provider limits too. */ }
        }
        throw IOException(TOO_LONG)
    }
}

/** Render callbacks from a replaced/failed document cannot enable its save action. */
internal class ReportImageRenderState {
    private var revision = 0L
    private var loading = false
    var ready = false
        private set

    fun beginLoad() { revision++; loading = true; ready = false }
    fun pageFinished(): Long? = revision.takeIf { loading }
    fun accepts(ticket: Long): Boolean = loading && ticket == revision
    fun rendered(ticket: Long): Boolean {
        if (!accepts(ticket)) return false
        ready = true
        loading = false
        return true
    }
    fun invalidate() { revision++; loading = false; ready = false }
}
