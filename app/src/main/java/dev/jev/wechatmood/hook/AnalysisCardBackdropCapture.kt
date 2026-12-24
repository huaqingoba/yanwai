package dev.jev.wechatmood.hook

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.core.PanelBlur
import java.io.Closeable
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One card owns weak view links; CPU cards join the shared coordinator of their root. */
internal class AnalysisCardBackdropCapture(target: View, root: View) {
    private val cardReference = WeakReference(target)
    private val rootReference = WeakReference(root)
    private var coordinator: RootBackdropCoordinator? = null
    private var closed = false
    private var memoryTrimmed = false
    private var cpuCaptureStarted = false
    private val visibleRect = Rect()
    private val rootOrigin = IntArray(2)
    private val cardOrigin = IntArray(2)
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
        startCapture()
    }

    private fun startCapture() {
        if (cpuCaptureStarted || closed) return
        cpuCaptureStarted = true
        FrostedAnalysisView.registerCapture(this)
        val root = rootReference.get() ?: return
        coordinator = coordinators.getOrPut(root) { RootBackdropCoordinator(root) }.also { it.join(this) }
    }

    fun updateVisibility() {
        if (closed || memoryTrimmed) return
        startCapture()
        coordinator?.updateVisibility()
    }

    fun refresh() {
        if (closed || memoryTrimmed) return
        startCapture()
        coordinator?.refresh()
    }

    fun stopForTrim() {
        if (closed) return
        memoryTrimmed = true
        coordinator?.trimMemory()
        handler?.removeCallbacks(resumeAfterTrim)
        handler?.postDelayed(resumeAfterTrim, 1_000L)
    }

    fun trimMemory() = stopForTrim()
    internal fun releaseBackdropForTrim() {
        (cardReference.get() as? FrostedAnalysisView)?.releaseBackdropForTrim()
    }

    internal fun isCardVisible(root: View): Boolean {
        if (closed || memoryTrimmed) return false
        val card = cardReference.get() ?: return false
        if (!card.isAttachedToWindow || !root.isAttachedToWindow || card.width <= 0 || card.height <= 0 ||
            !card.isShown || !root.isShown || card.windowVisibility != View.VISIBLE ||
            root.windowVisibility != View.VISIBLE) return false
        return runCatching {
            card.getLocalVisibleRect(visibleRect) && visibleRect.width() > 0 && visibleRect.height() > 0
        }
            .getOrDefault(true)
    }

    internal fun deliver(frame: SharedAnalysisBackdrop, root: View) {
        deliver(frame, root, capturePosition(root) ?: return)
    }

    internal fun capturePosition(root: View): AnalysisCardCapturePosition? {
        val card = cardReference.get() as? FrostedAnalysisView ?: return null
        if (!isCardVisible(root)) return null
        try {
            root.getLocationOnScreen(rootOrigin)
            card.getLocationOnScreen(cardOrigin)
            return AnalysisCardCapturePosition(cardOrigin[0] - rootOrigin[0], cardOrigin[1] - rootOrigin[1],
                card.width, card.height)
        } catch (_: Throwable) {
            return null
        }
    }

    internal fun deliver(frame: SharedAnalysisBackdrop, root: View, position: AnalysisCardCapturePosition) {
        val card = cardReference.get() as? FrostedAnalysisView ?: return
        if (!isCardVisible(root) || !frame.retain()) return
        val area = AnalysisCardBackdrop.cardArea(root.width, root.height,
            position.left, position.top, position.width, position.height)
        if (area == null) frame.release()
        else card.acceptSharedBackdrop(frame.backdrop,
            RectF(area.left, area.top, area.right, area.bottom), root, position.left, position.top, frame::release)
    }

    fun close() {
        if (closed) return
        closed = true
        cardReference.get()?.removeOnLayoutChangeListener(targetLayoutListener)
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

internal data class AnalysisBackdropFrame(val image: Bitmap, val area: RectF) {
    fun recycle() { if (!image.isRecycled) image.recycle() }
}

private class AnalysisRootSnapshot(
    private val bitmap: Bitmap,
    private val area: RectF,
    private val lease: AnalysisRootCaptureBuffer.Lease<AnalysisRootCaptureRaster>,
) : Closeable {
    fun prepare(sigmaScreenPx: Float): AnalysisBackdropFrame {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val scale = bitmap.width / area.width()
        val radius = PanelBlur.radius(sigmaScreenPx, scale)
        val blurred = PanelBlur.boxBlur(pixels, bitmap.width, bitmap.height, radius)
        return AnalysisBackdropFrame(Bitmap.createBitmap(blurred, bitmap.width, bitmap.height,
            Bitmap.Config.ARGB_8888), RectF(area))
    }

    override fun close() = lease.close()
}

private fun snapshotAnalysisRoot(source: View, width: Int, height: Int,
    buffer: AnalysisRootCaptureBuffer<AnalysisRootCaptureRaster>): AnalysisRootSnapshot? {
    if (source.width <= 0 || source.height <= 0 || !source.isAttachedToWindow || !source.isShown ||
        source.windowVisibility != View.VISIBLE || width <= 0 || height <= 0 ||
        width > source.width || height > source.height) return null
    val area = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
    val lease = buffer.acquire(width, height)
    return try {
        val bitmap = lease.value.bitmap
        bitmap.eraseColor(0xFF18251F.toInt())
        val checkpoint = lease.value.canvas.save()
        try {
            lease.value.canvas.scale(width / area.width(), height / area.height())
            FrostedAnalysisView.withCaptureExcluded { source.draw(lease.value.canvas) }
        } finally { lease.value.canvas.restoreToCount(checkpoint) }
        AnalysisRootSnapshot(bitmap, area, lease)
    } catch (_: Exception) {
        lease.close()
        null
    } catch (_: OutOfMemoryError) {
        lease.close()
        null
    }
}

internal data class AnalysisCardCapturePosition(val left: Int, val top: Int, val width: Int, val height: Int)

/** A root frame is shared by visible cards and recycled only after the last card releases it. */
internal class SharedAnalysisBackdrop(val backdrop: AnalysisBackdropFrame) {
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
    private val state = AnalysisCardRefreshState()
    private val captureBuffer = AnalysisRootCaptureBuffer(
        create = { width, height ->
            AnalysisRootCaptureRaster(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))
        },
        matches = { raster, width, height ->
            !raster.bitmap.isRecycled && raster.bitmap.width == width && raster.bitmap.height == height
        },
        dispose = { raster -> if (!raster.bitmap.isRecycled) raster.bitmap.recycle() },
    )
    private val handler = runCatching { Handler(Looper.getMainLooper()) }.getOrNull()
    private var observer: ViewTreeObserver? = null
    private var worker: ThreadPoolExecutor? = null
    private var closed = false
    private var lastSnapshotNullAt = -10_000L
    private var scheduledAt: Long? = null
    private val capture = Runnable {
        scheduledAt = null
        captureFrame()
    }
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        state.requestScrollFrame(SystemClock.uptimeMillis())
        schedule(restartDeadline = true)
    }
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        state.requestFrame()
        schedule()
    }

    fun join(member: AnalysisCardBackdropCapture) {
        if (closed) return
        members[member] = true
        state.requestFrame()
        updateVisibility()
    }

    fun leave(member: AnalysisCardBackdropCapture) {
        members.remove(member)
        if (members.isEmpty()) {
            state.stop()
            cancelCapture()
            captureBuffer.clear()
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
        if (state.running) schedule() else {
            cancelCapture()
            captureBuffer.clear()
        }
    }

    fun refresh() {
        if (closed) return
        state.refresh()
        schedule()
    }

    fun layoutChanged() {
        if (closed) return
        state.requestFrame()
        schedule()
    }

    fun trimMemory() {
        if (closed) return
        state.stop()
        cancelCapture()
        captureBuffer.clear()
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
        cancelCapture()
        captureBuffer.clear()
        members.keys.toList().forEach { it.releaseBackdropForTrim() }
        unlisten()
    }

    private fun schedule(restartDeadline: Boolean = false) {
        val main = handler ?: return
        val now = SystemClock.uptimeMillis()
        val delay = state.delay(now) ?: run { cancelCapture(); return }
        val dueAt = now + delay
        // Keep an already queued deadline; a stream of scroll callbacks must not postpone it.
        if (!restartDeadline && scheduledAt?.let { it <= dueAt } == true) return
        cancelCapture()
        scheduledAt = dueAt
        if (!main.postAtTime(capture, dueAt)) scheduledAt = null
    }

    private fun cancelCapture() {
        handler?.removeCallbacks(capture)
        scheduledAt = null
    }

    private fun captureFrame() {
        updateVisibility()
        val root = rootReference.get() ?: return
        val now = SystemClock.uptimeMillis()
        val ticket = state.begin(now) ?: return
        cancelCapture()
        val positions = members.keys.mapNotNull { member ->
            member.capturePosition(root)?.let { member to it }
        }.toMap()
        val size = AnalysisCardBackdrop.captureSize(root.width, root.height)
        if (ModulePrefs.panelStyle.blur == 0) {
            state.complete(ticket)
            return
        }
        val image = if (size != null) snapshotAnalysisRoot(root, size.width, size.height, captureBuffer) else null
        if (image == null) {
            val time = SystemClock.uptimeMillis()
            if (time - lastSnapshotNullAt >= 10_000L) {
                lastSnapshotNullAt = time
                MoodLog.w("ANALYSIS_CARD_SHARED_SNAPSHOT_NULL")
            }
            accept(ticket, null, positions)
            return
        }
        val reference = WeakReference(this)
        val main = handler ?: run { image.close(); accept(ticket, null, positions); return }
        try {
            val executor = worker ?: ThreadPoolExecutor(0, 1, 1L, TimeUnit.SECONDS,
                ArrayBlockingQueue<Runnable>(1), { task ->
                    Thread(task, "YanwaiAnalysisBackdropBlur").apply {
                        isDaemon = true
                        priority = Thread.NORM_PRIORITY - 1
                    }
                }).also { worker = it }
            executor.execute {
                val density = root.resources.displayMetrics.density
                val sigma = ModulePrefs.panelStyle.blurSigmaDp * density
                val frame = try { image.use { it.prepare(sigma) } }
                    catch (_: Exception) { null }
                    catch (_: OutOfMemoryError) { null }
                main.post { reference.get()?.accept(ticket, frame, positions) ?: frame?.recycle() }
            }
        } catch (_: Exception) {
            image.close()
            accept(ticket, null, positions)
        } catch (_: OutOfMemoryError) {
            image.close()
            accept(ticket, null, positions)
        }
    }

    private fun accept(ticket: Long, frame: AnalysisBackdropFrame?, positions: Map<AnalysisCardBackdropCapture, AnalysisCardCapturePosition>) {
        if (closed) { state.complete(ticket); frame?.recycle(); return }
        updateVisibility()
        val current = state.complete(ticket)
        if (!current || frame == null) {
            frame?.recycle()
            schedule()
            return
        }
        val root = rootReference.get()
        if (root == null) { frame.recycle(); stop(); return }
        val shared = SharedAnalysisBackdrop(frame)
        members.keys.toList().forEach { member -> positions[member]?.let { member.deliver(shared, root, it) } }
        shared.release() // Card owners now hold the same immutable, blurred texture.
        schedule()
    }
}
