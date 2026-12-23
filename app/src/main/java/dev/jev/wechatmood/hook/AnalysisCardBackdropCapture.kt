package dev.jev.wechatmood.hook

import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.glass.GlassBackdrop
import dev.jev.wechatmood.glass.GpuGlassBackdrop
import dev.jev.wechatmood.glass.isDescendant
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One card owns weak view links; CPU cards join the shared coordinator of their root. */
internal class AnalysisCardBackdropCapture(target: View, root: View) {
    private val cardReference = WeakReference(target)
    private val rootReference = WeakReference(root)
    private var gpuBackdrop: GpuGlassBackdrop? = createGpuBackdrop(target, root)
    private var coordinator: RootBackdropCoordinator? = null
    private var closed = false
    private var memoryTrimmed = false
    private var cpuCaptureStarted = false
    private val targetLayoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom,
        oldLeft, oldTop, oldRight, oldBottom ->
        if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) coordinator?.layoutChanged()
    }
    private val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    private val resumeAfterTrim = Runnable {
        if (!closed) {
            memoryTrimmed = false
            updateVisibility()
        }
    }

    init {
        target.addOnLayoutChangeListener(targetLayoutListener)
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
        } catch (_: OutOfMemoryError) {
            MoodLog.w("GLASS_GPU_FALLBACK reason=oom")
            null
        } catch (_: Throwable) {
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
        val root = rootReference.get() ?: return
        coordinator = coordinators.getOrPut(root) { RootBackdropCoordinator(root) }.also { it.join(this) }
    }

    private fun onGpuFallback(reason: String) {
        gpuBackdrop?.close()
        gpuBackdrop = null
        MoodLog.i("ANALYSIS_CARD_GPU mode=cpu reason=$reason w=${cardReference.get()?.width ?: 0} " +
            "h=${cardReference.get()?.height ?: 0}")
        startCpuCapture()
        updateVisibility()
    }

    fun updateVisibility() {
        if (closed || memoryTrimmed) return
        gpuBackdrop?.let {
            it.updateVisibility()
            return
        }
        startCpuCapture()
        coordinator?.updateVisibility()
    }

    fun refresh() {
        if (closed || memoryTrimmed) return
        gpuBackdrop?.let {
            if (!it.refreshMaterial()) it.requestRecord()
            return
        }
        startCpuCapture()
        coordinator?.refresh()
    }

    fun stopForTrim() {
        if (closed) return
        gpuBackdrop?.let {
            it.updateVisibility()
            return
        }
        memoryTrimmed = true
        coordinator?.trimMemory()
        handler?.removeCallbacks(resumeAfterTrim)
        handler?.postDelayed(resumeAfterTrim, 1_000L)
    }

    fun trimMemory() = stopForTrim()
    fun drawGpu(canvas: Canvas): Boolean = gpuBackdrop?.draw(canvas) == true
    fun isGpuMode(): Boolean = gpuBackdrop != null
    internal fun releaseBackdropForTrim() {
        (cardReference.get() as? FrostedAnalysisView)?.releaseBackdropForTrim()
    }

    internal fun isCardVisible(root: View): Boolean {
        if (closed || memoryTrimmed) return false
        val card = cardReference.get() ?: return false
        if (!card.isAttachedToWindow || !root.isAttachedToWindow || card.width <= 0 || card.height <= 0 ||
            !card.isShown || !root.isShown || card.windowVisibility != View.VISIBLE ||
            root.windowVisibility != View.VISIBLE) return false
        return runCatching { Rect().let { card.getLocalVisibleRect(it) && it.width() > 0 && it.height() > 0 } }
            .getOrDefault(true)
    }

    internal fun deliver(frame: SharedAnalysisBackdrop, root: View) {
        val card = cardReference.get() as? FrostedAnalysisView ?: return
        if (!isCardVisible(root) || !frame.retain()) return
        val rootOrigin = IntArray(2)
        val cardOrigin = IntArray(2)
        try {
            root.getLocationOnScreen(rootOrigin)
            card.getLocationOnScreen(cardOrigin)
            val area = AnalysisCardBackdrop.cardArea(root.width, root.height,
                cardOrigin[0] - rootOrigin[0], cardOrigin[1] - rootOrigin[1], card.width, card.height)
            if (area == null) frame.release()
            else card.acceptSharedBackdrop(frame.backdrop,
                RectF(area.left, area.top, area.right, area.bottom), frame::release)
        } catch (_: Throwable) {
            frame.release()
        }
    }

    fun close() {
        if (closed) return
        closed = true
        cardReference.get()?.removeOnLayoutChangeListener(targetLayoutListener)
        gpuBackdrop?.close()
        gpuBackdrop = null
        handler?.removeCallbacks(resumeAfterTrim)
        coordinator?.leave(this)
        coordinator = null
        FrostedAnalysisView.unregisterCapture(this)
        cardReference.clear()
        rootReference.clear()
    }

    private companion object {
        val coordinators = WeakHashMap<View, RootBackdropCoordinator>()
    }
}

/** A root frame is shared by visible cards and recycled only after the last card releases it. */
internal class SharedAnalysisBackdrop(val backdrop: GlassBackdrop) {
    private var references = 1 // Coordinator's publication reference.

    @Synchronized fun retain(): Boolean {
        if (references <= 0) return false
        references++
        return true
    }

    @Synchronized fun release() {
        if (references <= 0) return
        references--
        if (references == 0) backdrop.recycle()
    }
}

/** Exactly one low-resolution root capture and one blur worker serve every visible card. */
private class RootBackdropCoordinator(root: View) {
    private val rootReference = WeakReference(root)
    private val members = WeakHashMap<AnalysisCardBackdropCapture, Boolean>()
    private val gate = ScrollIdleGate(AnalysisCardBackdrop.SCROLL_IDLE_MS)
    private val state = AnalysisCardRefreshState().also {
        it.attachScrollGate(gate)
    }
    private val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    private var observer: ViewTreeObserver? = null
    private var worker: ThreadPoolExecutor? = null
    private var closed = false
    private var lastSnapshotNullAt = -10_000L
    private val capture = Runnable { captureFrame() }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        gate.onScroll(SystemClock.uptimeMillis())
        schedule()
    }
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        gate.onScroll(SystemClock.uptimeMillis())
        state.refresh()
        schedule()
    }

    fun join(member: AnalysisCardBackdropCapture) {
        if (closed) return
        members[member] = true
        state.refresh()
        updateVisibility()
    }

    fun leave(member: AnalysisCardBackdropCapture) {
        members.remove(member)
        if (members.isEmpty()) {
            state.stop()
            handler?.removeCallbacks(capture)
            unlisten()
        } else updateVisibility()
    }

    fun updateVisibility() {
        if (closed) return
        val root = rootReference.get() ?: run { stop(); return }
        listen(root)
        val visible = members.keys.filter { it.isCardVisible(root) }
        members.keys.filterNot(visible::contains).forEach { it.releaseBackdropForTrim() }
        state.updateVisibility(visible.isNotEmpty() && root.isAttachedToWindow,
            visible.isNotEmpty() && root.isShown, root.windowVisibility == View.VISIBLE)
        if (state.running) schedule() else handler?.removeCallbacks(capture)
    }

    fun refresh() {
        if (closed) return
        state.refresh()
        schedule()
    }

    fun layoutChanged() {
        if (closed) return
        gate.onScroll(SystemClock.uptimeMillis())
        refresh()
    }

    fun trimMemory() {
        if (closed) return
        state.stop()
        handler?.removeCallbacks(capture)
        members.keys.toList().forEach { it.releaseBackdropForTrim() }
    }

    private fun listen(root: View) {
        val next = root.viewTreeObserver.takeIf { it.isAlive } ?: return
        if (observer === next) return
        unlisten()
        observer = next
        next.addOnScrollChangedListener(scrollListener)
        next.addOnGlobalLayoutListener(layoutListener)
    }

    private fun unlisten() {
        observer?.takeIf { it.isAlive }?.let {
            it.removeOnScrollChangedListener(scrollListener)
            it.removeOnGlobalLayoutListener(layoutListener)
        }
        observer = null
    }

    private fun stop() {
        state.stop()
        handler?.removeCallbacks(capture)
        members.keys.toList().forEach { it.releaseBackdropForTrim() }
        unlisten()
    }

    private fun schedule() {
        val main = handler ?: return
        val now = SystemClock.uptimeMillis()
        val delay = maxOf(state.delay(now) ?: return, gate.remaining(now))
        main.removeCallbacks(capture)
        main.postDelayed(capture, delay)
    }

    private fun captureFrame() {
        updateVisibility()
        val root = rootReference.get() ?: return
        val now = SystemClock.uptimeMillis()
        if (!gate.isIdle(now)) { schedule(); return }
        val ticket = state.begin(now) ?: return
        handler?.removeCallbacks(capture)
        val size = AnalysisCardBackdrop.captureSize(root.width, root.height)
        val image = if (size != null) {
            GlassBackdrop.snapshotAnalysisRoot(root, size.width, size.height)
        } else null
        if (image == null) {
            val time = SystemClock.uptimeMillis()
            if (time - lastSnapshotNullAt >= 10_000L) {
                lastSnapshotNullAt = time
                MoodLog.w("ANALYSIS_CARD_SHARED_SNAPSHOT_NULL")
            }
            accept(ticket, null)
            return
        }
        val reference = WeakReference(this)
        val main = handler ?: run { image.close(); accept(ticket, null); return }
        try {
            val executor = worker ?: ThreadPoolExecutor(0, 1, 1L, TimeUnit.SECONDS,
                ArrayBlockingQueue<Runnable>(1), { task ->
                    Thread(task, "YanwaiAnalysisRootGlassBlur").apply {
                        isDaemon = true
                        priority = Thread.NORM_PRIORITY - 1
                    }
                }).also { worker = it }
            executor.execute {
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
        val now = SystemClock.uptimeMillis()
        val current = state.complete(ticket, now)
        if (closed) { frame?.recycle(); return }
        updateVisibility()
        if (!current || !gate.isIdle(now) || frame == null) {
            frame?.recycle()
            schedule()
            return
        }
        val root = rootReference.get()
        if (root == null) { frame.recycle(); stop(); return }
        val shared = SharedAnalysisBackdrop(frame)
        members.keys.filter { it.isCardVisible(root) }.toList().forEach { it.deliver(shared, root) }
        shared.release() // Card owners now hold the same immutable, blurred texture.
        schedule()
    }
}
