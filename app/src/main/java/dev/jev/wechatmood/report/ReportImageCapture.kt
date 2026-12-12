package dev.jev.wechatmood.report

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.webkit.WebView

/** Used on the UI thread, by the existing WebView in either report reader. */
internal class ReportImageCapture(private val web: WebView, private val onReadyChanged: () -> Unit) {
    private val state = ReportImageRenderState()
    val isReady get() = state.ready

    fun beginLoad() { state.beginLoad(); onReadyChanged() }
    fun invalidate() { state.invalidate(); onReadyChanged() }

    fun onPageFinished() {
        val ticket = state.pageFinished() ?: return
        web.post {
            if (!state.accepts(ticket)) return@post
            // Page-finished alone does not guarantee Chromium has submitted its chart/text drawing.
            web.postVisualStateCallback(ticket, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) {
                    web.postOnAnimation {
                        if (state.rendered(ticket)) onReadyChanged()
                    }
                }
            })
        }
    }

    @Suppress("DEPRECATION")
    fun capture(background: Int): Bitmap {
        check(Looper.myLooper() == Looper.getMainLooper()) { "报告截图必须在界面线程生成" }
        check(isReady && web.isAttachedToWindow && web.isShown && web.progress == 100) { "报告尚未完成渲染，请稍后再试" }
        val size = ReportImageSize.fromWebView(web.width, web.contentHeight, web.scale)
        val runtime = Runtime.getRuntime()
        val budget = ReportImagePlan.memoryBudget(runtime.maxMemory(), runtime.totalMemory() - runtime.freeMemory())
        val scrollX = web.scrollX
        val scrollY = web.scrollY
        val horizontalBar = web.isHorizontalScrollBarEnabled
        val verticalBar = web.isVerticalScrollBarEnabled
        try {
            web.scrollTo(0, 0)
            web.isHorizontalScrollBarEnabled = false
            web.isVerticalScrollBarEnabled = false
            return ReportImagePlan.allocate(size, budget) { attempt ->
                val config = when (attempt.color) {
                    ReportImageColor.ARGB_8888 -> Bitmap.Config.ARGB_8888
                    ReportImageColor.RGB_565 -> Bitmap.Config.RGB_565
                }
                val bitmap = Bitmap.createBitmap(attempt.width, attempt.height, config)
                try {
                    bitmap.density = web.resources.displayMetrics.densityDpi
                    bitmap.setHasAlpha(false)
                    bitmap.eraseColor(background or 0xff000000.toInt())
                    val canvas = Canvas(bitmap)
                    // Uniform scaling retains the bottom of the page, including at reduced resolution.
                    canvas.scale(attempt.scale.toFloat(), attempt.scale.toFloat())
                    web.draw(canvas)
                    bitmap
                } catch (error: Throwable) {
                    bitmap.recycle()
                    throw error
                }
            }
        } finally {
            web.scrollTo(scrollX, scrollY)
            web.isHorizontalScrollBarEnabled = horizontalBar
            web.isVerticalScrollBarEnabled = verticalBar
        }
    }

    companion object {
        /** Call before constructing the report WebView, including inside the host's creation scope. */
        fun prepareWebView() = WebView.enableSlowWholeDocumentDraw()
    }
}
