package dev.jev.wechatmood.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import dev.jev.wechatmood.glass.GlassBackdrop
import java.lang.ref.WeakReference
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Per-card scheduler. It keeps only weak View links and owns at most one prepared capture. */
internal class AnalysisCardBackdropCapture(target: View, root: View) {
    private val cardReference = WeakReference(target)
    private val rootReference = WeakReference(root)
    private val state = AnalysisCardRefreshState(intervalMs = 200L)
    // Android's local unit-test stubs have no Looper. Production always has a main Looper;
    // a missing Handler simply leaves the existing palette fallback available in JVM tests.
    private val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    private var worker: ThreadPoolExecutor? = null
    private var closed = false
    private var memoryTrimmed = false
    private val capture = Runnable { captureFrame() }
    private val resumeAfterTrim = Runnable {
        if (!closed) {
            memoryTrimmed = false
            updateVisibility()
        }
    }

    init { FrostedAnalysisView.registerCapture(this) }

    fun updateVisibility() {
        if (closed || memoryTrimmed) return
        val card = cardReference.get()
        val root = rootReference.get()
        val attached = handler != null && card != null && root != null && card.isAttachedToWindow &&
            root.isAttachedToWindow && card.width > 0 && card.height > 0 && root.width > 0 && root.height > 0
        val shown = card?.isShown == true && root?.isShown == true
        val visible = card?.windowVisibility == View.VISIBLE && root?.windowVisibility == View.VISIBLE
        val changed = state.updateVisibility(attached, shown, visible)
        if (state.running) schedule()
        else if (changed) {
            handler?.removeCallbacks(capture)
            shutdownWorker()
            (card as? FrostedAnalysisView)?.releaseBackdropForTrim()
        }
    }

    fun refresh() {
        if (closed) return
        state.refresh()
        handler?.removeCallbacks(capture)
        updateVisibility()
        schedule()
    }

    private fun schedule() {
        val main = handler ?: return
        state.delay(SystemClock.uptimeMillis())?.let { delay ->
            main.removeCallbacks(capture)
            main.postDelayed(capture, delay)
        }
    }

    private fun captureFrame() {
        if (closed) return
        updateVisibility()
        val ticket = state.begin(SystemClock.uptimeMillis()) ?: return
        handler?.removeCallbacks(capture)
        val card = cardReference.get() as? FrostedAnalysisView
        val root = rootReference.get()
        val image = if (card != null && root != null) {
            // Hide every analysis card while drawing the host; the target alpha is also restored
            // by GlassBackdrop.snapshot, so no card can be sampled into any card's own frame.
            FrostedAnalysisView.capturing = true
            try { GlassBackdrop.snapshot(root, card, excludeTarget = true) }
            finally { FrostedAnalysisView.capturing = false }
        } else null
        if (image == null) {
            accept(ticket, null)
            return
        }
        val reference = WeakReference(this)
        val main = handler ?: run { image.close(); accept(ticket, null); return }
        try {
            val executor = worker ?: ThreadPoolExecutor(0, 1, 1L, TimeUnit.SECONDS,
                ArrayBlockingQueue<Runnable>(1), { task ->
                    Thread(task, "YanwaiAnalysisGlassBlur").apply {
                        isDaemon = true
                        priority = Thread.NORM_PRIORITY - 1
                    }
                }).also { worker = it }
            executor.execute {
                // The worker touches a software bitmap only. View access and publication stay on main.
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
        val current = state.complete(ticket)
        updateVisibility()
        val card = cardReference.get() as? FrostedAnalysisView
        if (current && state.running && card != null && frame != null) card.acceptBackdrop(frame)
        else frame?.recycle()
        schedule()
    }

    fun stopForTrim() {
        if (closed) return
        memoryTrimmed = true
        state.stop()
        handler?.removeCallbacks(capture)
        handler?.removeCallbacks(resumeAfterTrim)
        shutdownWorker()
        (cardReference.get() as? FrostedAnalysisView)?.releaseBackdropForTrim()
        handler?.postDelayed(resumeAfterTrim, 1_000L)
    }

    private fun shutdownWorker() {
        worker?.shutdown()
        worker = null
    }

    fun trimMemory() = stopForTrim()

    fun close() {
        if (closed) return
        closed = true
        state.stop()
        handler?.removeCallbacks(capture)
        handler?.removeCallbacks(resumeAfterTrim)
        shutdownWorker()
        FrostedAnalysisView.unregisterCapture(this)
    }
}
