package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.PanelBlur
import dev.jev.wechatmood.core.PanelStyleSettings
import java.lang.ref.WeakReference
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/** Only this drawable's rounded panel bounds receive the captured/blurred Activity pixels. */
internal class ReplyPanelBackdropDrawable(
    private val dialogSurface: Int,
    density: Float,
    private val cornerRadiusDp: Int = ReplyPanelBackdropPolicy.CORNER_RADIUS_DP,
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val panelBounds = RectF()
    private val clip = Path()
    private val matrix = Matrix()
    private var density = density
    private var radiusPx = cornerRadiusDp * density
    private var tintAlpha = ReplyPanelBackdropPolicy.tintAlpha(PanelStyleSettings.DEFAULT)
    private var drawableAlpha = 255
    private var blurred: Bitmap? = null
    private var decorWidth = 0
    private var decorHeight = 0
    private var decorOrigin = 0 to 0
    private var panelOrigin = 0 to 0
    val hasSnapshot get() = blurred != null
    val captureWidth get() = blurred?.width ?: 0
    val captureHeight get() = blurred?.height ?: 0

    fun setStyle(style: PanelStyleSettings, density: Float) {
        tintAlpha = ReplyPanelBackdropPolicy.tintAlpha(style)
        this.density = density
        radiusPx = cornerRadiusDp * density
        updateGeometry()
        invalidateSelf()
    }

    fun align(decorX: Int, decorY: Int, panelX: Int, panelY: Int) {
        val nextDecor = decorX to decorY
        val nextPanel = panelX to panelY
        if (decorOrigin == nextDecor && panelOrigin == nextPanel) return
        decorOrigin = nextDecor
        panelOrigin = nextPanel
        invalidateSelf()
    }

    fun setSnapshot(image: Bitmap, decorWidth: Int, decorHeight: Int) {
        val previous = blurred
        blurred = image
        this.decorWidth = decorWidth
        this.decorHeight = decorHeight
        invalidateSelf()
        previous?.recycle()
    }

    fun release() {
        val previous = blurred
        blurred = null
        previous?.recycle()
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) = updateGeometry()
    private fun updateGeometry() {
        panelBounds.set(bounds)
        clip.reset()
        clip.addRoundRect(panelBounds, radiusPx, radiusPx, Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        val checkpoint = canvas.save()
        try {
            canvas.clipPath(clip)
            paint.style = Paint.Style.FILL
            paint.alpha = drawableAlpha
            blurred?.takeUnless { it.isRecycled }?.let { image ->
                val scaleX = image.width.toFloat() / decorWidth
                val scaleY = image.height.toFloat() / decorHeight
                val offset = ReplyPanelBackdropPolicy.offsetForPanel(decorOrigin, panelOrigin, scaleX, scaleY)
                matrix.setScale(1f / scaleX, 1f / scaleY)
                matrix.postTranslate(panelBounds.left - offset.first / scaleX,
                    panelBounds.top - offset.second / scaleY)
                canvas.drawBitmap(image, matrix, paint)
            }
            // With no snapshot this same single tint is the fallback; never double its opacity.
            if (tintAlpha > 0f) {
                paint.color = dialogSurface
                paint.alpha = (tintAlpha * drawableAlpha).roundToInt()
                canvas.drawRoundRect(panelBounds, radiusPx, radiusPx, paint)
            }
        } finally { canvas.restoreToCount(checkpoint) }
    }

    override fun getOutline(outline: Outline) { outline.setRoundRect(bounds, radiusPx) }
    override fun setAlpha(alpha: Int) { drawableAlpha = alpha.coerceIn(0, 255); invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Main-thread decor capture, one background CPU blur, main-thread publication and disposal. */
internal class ReplyPanelBackdropCapture(
    private val rootDecor: View,
    private val panel: View,
    private val drawable: ReplyPanelBackdropDrawable,
    private val onChanged: () -> Unit,
) {
    private data class Snapshot(val pixels: IntArray, val width: Int, val height: Int,
        val decorWidth: Int, val decorHeight: Int) {
        val scale get() = minOf(width.toFloat() / decorWidth, height.toFloat() / decorHeight)
    }
    private val main = Handler(Looper.getMainLooper())
    private val state = ReplyPanelBackdropState()
    private var source: Snapshot? = null
    private var worker: ExecutorService? = null
    private var closed = false
    private var retries = 0
    private val decorOrigin = IntArray(2)
    private val panelOrigin = IntArray(2)
    var renderedRadius = 0
        private set
    var renderedSigmaPx = 0f
        private set
    private val captureFrame = Runnable { capture() }
    private val rootLayoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom,
        oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) refresh()
    }
    private val panelLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        align()
        onChanged()
    }
    private val preDrawListener = ViewTreeObserver.OnPreDrawListener { align(); true }
    private val observer = panel.viewTreeObserver

    init {
        rootDecor.addOnLayoutChangeListener(rootLayoutListener)
        panel.addOnLayoutChangeListener(panelLayoutListener)
        observer.addOnPreDrawListener(preDrawListener)
        refresh()
    }

    fun setStyle(style: PanelStyleSettings, density: Float) {
        drawable.setStyle(style, density)
        state.style(ReplyPanelBackdropPolicy.blurSigmaPx(style, density))
        prepareBlur()
    }

    /** Panel page/height changes only realign the full-decor texture; they never request capture. */
    fun refresh() {
        if (closed) return
        retries = 0
        panel.removeCallbacks(captureFrame)
        panel.postOnAnimation(captureFrame)
    }

    private fun align() {
        if (closed) return
        runCatching {
            rootDecor.getLocationOnScreen(decorOrigin)
            panel.getLocationOnScreen(panelOrigin)
            drawable.align(decorOrigin[0], decorOrigin[1], panelOrigin[0], panelOrigin[1])
        }
    }

    private fun capture() {
        if (closed || !panel.isAttachedToWindow) return
        val snapshot = snapshotRoot()
        if (snapshot == null) {
            if (retries++ < ReplyPanelBackdropPolicy.CAPTURE_RETRIES) panel.postOnAnimation(captureFrame)
            else MoodLog.w("PANEL_BACKDROP_CAPTURE_FAILED attempts=${retries}")
            return // Retain the last good frame (or the tint fallback).
        }
        source = snapshot
        state.captured()
        align()
        prepareBlur()
    }

    private fun snapshotRoot(): Snapshot? {
        if (!rootDecor.isAttachedToWindow || !rootDecor.isShown || rootDecor.windowVisibility != View.VISIBLE) return null
        val decorW = rootDecor.width
        val decorH = rootDecor.height
        val (width, height) = ReplyPanelBackdropPolicy.captureSize(decorW, decorH)
        if (width <= 0 || height <= 0) return null
        return runCatching {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.scale(width.toFloat() / decorW, height.toFloat() / decorH)
                // The drawer is a separate Window. Exclude injected analysis cards in the Activity.
                FrostedAnalysisView.withCaptureExcluded { rootDecor.draw(canvas) }
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                if (ReplyPanelBackdropPolicy.hasUsableContent(pixels)) Snapshot(pixels, width, height, decorW, decorH)
                else null
            } finally { bitmap.recycle() }
        }.onFailure { MoodLog.w("PANEL_BACKDROP_CAPTURE_FAILED error=${it.javaClass.simpleName}") }.getOrNull()
    }

    private fun prepareBlur() {
        val snapshot = source ?: return
        val request = state.begin() ?: return
        val radius = PanelBlur.radius(request.sigmaPx, snapshot.scale)
        val reference = WeakReference(this)
        val handler = main
        try {
            val executor = worker ?: Executors.newSingleThreadExecutor { task ->
                Thread(task, "YanwaiReplyPanelBackdrop").apply { isDaemon = true }
            }.also { worker = it }
            executor.execute {
                val image = runCatching {
                    val pixels = PanelBlur.boxBlur(snapshot.pixels, snapshot.width, snapshot.height, radius)
                    Bitmap.createBitmap(pixels, snapshot.width, snapshot.height, Bitmap.Config.ARGB_8888)
                        .apply { density = Bitmap.DENSITY_NONE }
                }.getOrNull()
                if (!handler.post {
                    reference.get()?.accept(request, snapshot, radius, image) ?: image?.recycle()
                }) image?.recycle()
            }
        } catch (_: Exception) { accept(request, snapshot, radius, null) }
        catch (_: OutOfMemoryError) { accept(request, snapshot, radius, null) }
    }

    private fun accept(request: ReplyPanelBackdropState.Request, snapshot: Snapshot, radius: Int, image: Bitmap?) {
        if (state.complete(request, image != null) && image != null) {
            drawable.setSnapshot(image, snapshot.decorWidth, snapshot.decorHeight)
            renderedRadius = radius
            renderedSigmaPx = request.sigmaPx
            panel.invalidate()
            onChanged()
        } else {
            image?.recycle()
            if (!closed && image == null) MoodLog.w("PANEL_BACKDROP_BLUR_FAILED")
        }
        if (!closed) prepareBlur() // Only the newest source/style can run next; failed work does not spin.
    }

    fun close() {
        if (closed) return
        closed = true
        state.close()
        panel.removeCallbacks(captureFrame)
        rootDecor.removeOnLayoutChangeListener(rootLayoutListener)
        panel.removeOnLayoutChangeListener(panelLayoutListener)
        if (observer.isAlive) observer.removeOnPreDrawListener(preDrawListener)
        source = null
        worker?.shutdown()
        worker = null
        drawable.release()
    }
}
