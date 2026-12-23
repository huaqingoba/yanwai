package dev.jev.wechatmood.glass

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.hook.ScrollIdleGate
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Owned by the target's attach listener, never a global View/Activity registry. */
internal class LiveGlassBackdropBinding(target: View, source: View, drawable: LiveBackdropDrawable,
    intervalMs: Long) : View.OnAttachStateChangeListener, AutoCloseable {
    private val targetReference = WeakReference(target)
    private val sourceReference = WeakReference(source)
    private val drawableReference = WeakReference(drawable)
    private val handler = Handler(Looper.getMainLooper())
    private val poller = LiveBackdropPoller(intervalMs)
    private val scrollGate = ScrollIdleGate(CPU_SCROLL_IDLE_MS)
    private var observer: ViewTreeObserver? = null
    private var worker: ThreadPoolExecutor? = null
    private var suspended = false
    private var closed = false
    private var frameLogged = false
    private var refreshAfterCurrent = false
    private var lastSnapshotNullLogAt = -SNAPSHOT_NULL_LOG_INTERVAL_MS
    private val capture = Runnable { captureFrame() }
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { updateVisibility() }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        scrollGate.onScroll(SystemClock.uptimeMillis())
        if (poller.inFlight) refreshAfterCurrent = true else poller.refresh()
        schedule()
    }

    init {
        drawable.setLiveMaterialRefresh(::refresh)
        target.addOnAttachStateChangeListener(this)
        if (target.isAttachedToWindow) onViewAttachedToWindow(target)
    }

    override fun onViewAttachedToWindow(v: View) {
        if (closed) return
        unlisten()
        observer = v.viewTreeObserver.also {
            it.addOnGlobalLayoutListener(layoutListener)
            it.addOnScrollChangedListener(scrollListener)
        }
        updateVisibility()
    }

    override fun onViewDetachedFromWindow(v: View) {
        stop()
        unlisten()
        drawableReference.get()?.setBackdrop(null)
    }

    /** A suspended owner owns the live background; do not retain or prepare CPU textures. */
    fun setSuspended(suspended: Boolean) {
        if (closed) return
        this.suspended = suspended
        if (suspended) {
            stop()
            drawableReference.get()?.setBackdrop(null)
        } else updateVisibility()
    }

    private fun refresh() {
        if (closed || suspended || !poller.running) return
        if (poller.inFlight) refreshAfterCurrent = true
        else poller.refresh()
        schedule()
    }

    /** The drawer forwards visibility callbacks too, including Android 31-33 window hiding. */
    fun updateVisibility() {
        if (suspended) {
            stop()
            return
        }
        if (closed) return
        val target = targetReference.get()
        val source = sourceReference.get()
        val ready = target != null && source != null && target.width > 0 && target.height > 0 &&
            source.width > 0 && source.height > 0 && source.isAttachedToWindow && source.isShown &&
            source.windowVisibility == View.VISIBLE
        poller.updateVisibility(ready && target?.isAttachedToWindow == true,
            target?.isShown == true, target?.windowVisibility == View.VISIBLE)
        if (poller.running) schedule() else stop()
    }

    private fun schedule() {
        handler.removeCallbacks(capture)
        poller.delay(SystemClock.uptimeMillis())?.let { delay ->
            handler.postDelayed(capture, maxOf(delay, scrollGate.remaining(SystemClock.uptimeMillis())))
        }
    }

    private fun stop() {
        poller.stop()
        handler.removeCallbacks(capture)
        worker?.shutdown() // A running bitmap-only task releases its input in use/finally.
        worker = null
    }

    private fun unlisten() {
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnGlobalLayoutListener(layoutListener)
            it.removeOnScrollChangedListener(scrollListener)
        }
        observer = null
    }

    /** Popup owners can end the binding while their reused decor is still attached. */
    override fun close() {
        if (closed) return
        closed = true // Late bitmap work must never restart the poller or publish into a reused popup.
        stop()
        unlisten()
        targetReference.get()?.removeOnAttachStateChangeListener(this)
        drawableReference.get()?.setBackdrop(null)
        drawableReference.get()?.setLiveMaterialRefresh(null)
        targetReference.clear()
        sourceReference.clear()
        drawableReference.clear()
    }

    private fun captureFrame() {
        updateVisibility()
        val now = SystemClock.uptimeMillis()
        if (!scrollGate.isIdle(now)) {
            schedule()
            return
        }
        val ticket = poller.begin(now) ?: return
        handler.removeCallbacks(capture)
        val source = sourceReference.get()
        val target = targetReference.get()
        // Exclude the target only when source and target share a window.
        val image = if (source != null && target != null) {
            val sameWindow = target.windowToken != null && target.windowToken === source.windowToken
            // Existing contract: GlassBackdrop.snapshotForLiveFallback(source, target, excludeTarget = sameWindow)
            GlassBackdrop.snapshotForLiveFallback(source, target, excludeTarget = sameWindow,
                blurSigmaDp = drawableReference.get()?.liveBlurSigmaDp(),
                captureBleedDp = drawableReference.get()?.liveCaptureBleedDp())
        } else null
        if (image == null) {
            val now = SystemClock.uptimeMillis()
            if (now - lastSnapshotNullLogAt >= SNAPSHOT_NULL_LOG_INTERVAL_MS) {
                lastSnapshotNullLogAt = now
                MoodLog.w("GLASS_LIVE_SNAPSHOT_NULL")
            }
            accept(ticket, null)
            return
        }
        val reference = WeakReference(this)
        val main = handler
        try {
            val executor = worker ?: ThreadPoolExecutor(0, 1, 1L, TimeUnit.SECONDS,
                ArrayBlockingQueue<Runnable>(1), { task ->
                    Thread(task, "YanwaiGlassBlur").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
                }).also { worker = it }
            executor.execute {
                // No View is touched or strongly retained here. The old drawable frame stays installed.
                val frame = try { image.use { it.prepare() } }
                    catch (_: Exception) { null }
                    catch (_: OutOfMemoryError) { null }
                main.post { reference.get()?.accept(ticket, frame) ?: frame?.recycle() }
            }
        } catch (_: Exception) {
            image.close()
            accept(ticket, null)
        } catch (_: OutOfMemoryError) {
            image.close()
            accept(ticket, null)
        }
    }

    private fun accept(ticket: Long, frame: GlassBackdrop?) {
        val current = poller.complete(ticket)
        if (closed) {
            frame?.recycle()
            return
        }
        updateVisibility()
        val scrollIdle = scrollGate.isIdle(SystemClock.uptimeMillis())
        val drawable = drawableReference.get()
        if (current && scrollIdle && poller.running && frame != null && drawable != null) {
            drawable.setBackdrop(frame)
            if (!frameLogged) {
                frameLogged = true
                MoodLog.i("GLASS_LIVE_FRAME w=${frame.image.width} h=${frame.image.height} " +
                    "areaW=${frame.area.width()} areaH=${frame.area.height()} radius=${frame.blurRadius}")
            }
        } else frame?.recycle()
        if (refreshAfterCurrent) {
            refreshAfterCurrent = false
            poller.refresh()
            schedule()
        }
        // updateVisibility schedules at the next cadence, or sleeps with no callbacks while hidden.
    }

    companion object {
        private const val SNAPSHOT_NULL_LOG_INTERVAL_MS = 10_000L
        private const val CPU_SCROLL_IDLE_MS = 250L
    }
}
