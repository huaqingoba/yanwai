package dev.jev.wechatmood.hook

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Build
import android.graphics.Canvas
import android.view.View
import android.view.ViewTreeObserver
import dev.jev.wechatmood.glass.GlassBackdrop
import dev.jev.wechatmood.glass.GpuGlassBackdrop
import dev.jev.wechatmood.glass.isDescendant
import dev.jev.wechatmood.core.MoodLog
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Per-card scheduler. It keeps only weak View links and owns at most one prepared capture. */
internal class AnalysisCardBackdropCapture(target: View, root: View) {
    private val cardReference = WeakReference(target)
    private val rootReference = WeakReference(root)
    private val gate = scrollGates.getOrPut(root) { ScrollIdleGate() }
    private val state = AnalysisCardRefreshState(intervalMs = 500L).also { it.attachScrollGate(gate) }
    private var gpuBackdrop: GpuGlassBackdrop? = createGpuBackdrop(target, root)
    private var scrollObserver: WeakReference<ViewTreeObserver>? = null
    // Android's local unit-test stubs have no Looper. Production always has a main Looper;
    // a missing Handler simply leaves the existing palette fallback available in JVM tests.
    private val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    private var worker: ThreadPoolExecutor? = null
    private var closed = false
    private var memoryTrimmed = false
    private var cpuCaptureStarted = false
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        if (!closed) gate.onScroll(SystemClock.uptimeMillis())
    }
    private val capture = Runnable { captureFrame() }
    private val resumeAfterTrim = Runnable {
        if (!closed) {
            memoryTrimmed = false
            updateVisibility()
        }
    }

    init {
        if (gpuBackdrop == null) startCpuCapture()
    }

    private fun createGpuBackdrop(target: View, root: View): GpuGlassBackdrop? {
        if (isDescendant(target, root)) {
            MoodLog.i("ANALYSIS_CARD_GPU mode=cpu reason=target-in-source w=${target.width} h=${target.height}")
            return null
        }
        if (Build.VERSION.SDK_INT < 31) return null
        var fallbackPending: String? = null
        val candidate = try {
            GpuGlassBackdrop(
                target = target,
                source = root,
                radiusPx = 18f * target.resources.displayMetrics.density,
                density = target.resources.displayMetrics.density,
                excludeTarget = true,
                onFallback = { reason ->
                    fallbackPending = reason
                    if (gpuBackdrop != null) onGpuFallback(reason)
                },
            ).also { it.attach() }
        } catch (error: OutOfMemoryError) {
            MoodLog.w("GLASS_GPU_FALLBACK reason=oom")
            null
        } catch (error: Throwable) {
            MoodLog.w("GLASS_GPU_FALLBACK reason=effect-error")
            null
        }
        if (fallbackPending != null) {
            candidate?.close()
            onGpuFallback(fallbackPending!!)
            return null
        }
        return candidate
    }

    private fun startCpuCapture() {
        if (cpuCaptureStarted || closed) return
        cpuCaptureStarted = true
        FrostedAnalysisView.registerCapture(this)
        listenForScroll()
    }

    private fun onGpuFallback(reason: String) {
        gpuBackdrop?.close()
        gpuBackdrop = null
        MoodLog.i("ANALYSIS_CARD_GPU mode=cpu reason=$reason w=${cardReference.get()?.width ?: 0} " +
            "h=${cardReference.get()?.height ?: 0}")
        startCpuCapture()
        updateVisibility()
    }

    private fun listenForScroll() {
        val root = rootReference.get() ?: return
        val current = root.viewTreeObserver
        if (!current.isAlive || scrollObserver?.get() === current) return
        unlistenForScroll()
        root.viewTreeObserver.addOnScrollChangedListener(scrollListener)
        scrollObserver = WeakReference(current)
    }

    private fun unlistenForScroll() {
        val registered = scrollObserver?.get()
        registered?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scrollListener)
        // Android may merge/replace a pre-attach observer. Remove from the live root as well.
        val current = rootReference.get()?.viewTreeObserver
        if (current !== registered && current?.isAlive == true) current.removeOnScrollChangedListener(scrollListener)
        scrollObserver = null
    }

    fun updateVisibility() {
        gpuBackdrop?.let {
            it.updateVisibility()
            return
        }
        startCpuCapture()
        updateCaptureState()
        schedule()
    }

    private fun updateCaptureState() {
        if (closed || memoryTrimmed) return
        listenForScroll()
        val card = cardReference.get()
        val root = rootReference.get()
        val attached = handler != null && card != null && root != null && card.isAttachedToWindow &&
            root.isAttachedToWindow && card.width > 0 && card.height > 0 && root.width > 0 && root.height > 0
        val shown = card?.isShown == true && root?.isShown == true
        val visible = card?.windowVisibility == View.VISIBLE && root?.windowVisibility == View.VISIBLE
        val changed = state.updateVisibility(attached, shown, visible)
        if (changed && !state.running) {
            handler?.removeCallbacks(capture)
            shutdownWorker()
            (card as? FrostedAnalysisView)?.releaseBackdropForTrim()
        }
    }

    fun refresh() {
        if (closed) return
        gpuBackdrop?.let {
            it.requestRecord()
            return
        }
        state.refresh()
        handler?.removeCallbacks(capture)
        updateVisibility()
    }

    private fun schedule() {
        val main = handler ?: return
        val now = SystemClock.uptimeMillis()
        val delay = maxOf(state.delay(now) ?: return, gate.remaining(now))
        main.removeCallbacks(capture)
        main.postDelayed(capture, delay)
    }

    private fun captureFrame() {
        if (closed) return
        updateCaptureState()
        val now = SystemClock.uptimeMillis()
        if (!gate.isIdle(now)) {
            schedule()
            return
        }
        val ticket = state.begin(now) ?: return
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
        updateCaptureState()
        val now = SystemClock.uptimeMillis()
        val current = state.complete(ticket, now)
        if (!gate.isIdle(now)) {
            frame?.recycle()
            schedule()
            return
        }
        val card = cardReference.get() as? FrostedAnalysisView
        if (current && card != null && frame != null) card.acceptBackdrop(frame)
        else frame?.recycle()
        schedule()
    }

    fun stopForTrim() {
        if (closed) return
        gpuBackdrop?.let {
            it.updateVisibility()
            return
        }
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

    fun drawGpu(canvas: Canvas): Boolean = gpuBackdrop?.draw(canvas) == true

    fun isGpuMode(): Boolean = gpuBackdrop != null

    fun close() {
        if (closed) return
        closed = true
        gpuBackdrop?.close()
        gpuBackdrop = null
        unlistenForScroll()
        state.stop()
        handler?.removeCallbacks(capture)
        handler?.removeCallbacks(resumeAfterTrim)
        shutdownWorker()
        FrostedAnalysisView.unregisterCapture(this)
    }

    private companion object {
        // Main-thread only. Recycled rows inherit the window's recent scroll history; values
        // hold no Views, and each card still unregisters its own observer on close.
        val scrollGates = WeakHashMap<View, ScrollIdleGate>()
    }
}
