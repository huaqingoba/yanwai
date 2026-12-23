package dev.jev.wechatmood.glass

import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import androidx.annotation.RequiresApi
import dev.jev.wechatmood.core.MoodLog
import dev.jev.wechatmood.core.GlassMaterialSettings
import dev.jev.wechatmood.core.ModulePrefs
import dev.jev.wechatmood.hook.FrostedAnalysisView
import dev.jev.wechatmood.glass.glasmio.GlasmioMaterial
import dev.jev.wechatmood.glass.glasmio.GlasmioMaterialGeometry
import dev.jev.wechatmood.glass.glasmio.GlasmioGlassRefractionShader
import dev.jev.wechatmood.glass.glasmio.GlasmioBlurEffect
import dev.jev.wechatmood.glass.glasmio.GlasmioGlassDrawable
import dev.jev.wechatmood.glass.glasmio.GlasmioEffectChain
import dev.jev.wechatmood.glass.glasmio.GlasmioPressGlowShader
import java.lang.ref.WeakReference

/**
 * Returns true when [target] is [source] itself or is below it in the View parent chain.
 *
 * Recording a source that already contains the target would copy the target's cached
 * RenderNode display list into the backdrop node. The target then draws that node again,
 * creating a RenderNode cycle in RenderThread. Keep this policy separate from window-token
 * checks: two views may share a window without one being in the other's subtree.
 */
internal fun <T : Any> isInAncestorChain(target: T, source: T, parent: (T) -> T?): Boolean {
    var ancestor: T? = target
    while (ancestor != null) {
        if (ancestor === source) return true
        ancestor = parent(ancestor)
    }
    return false
}

internal fun isDescendant(target: View, source: View): Boolean =
    isInAncestorChain(target, source) { it.parent as? View }

/** Local RenderNode backdrop. It never owns a Window, Drawable, Activity or worker thread. */
internal class GpuGlassBackdrop(
    target: View,
    source: View,
    private val radiusPx: Float,
    private val density: Float,
    private val excludeTarget: Boolean = false,
    private val scaleFactor: Float = 1f,
    private val glasmioMaterial: GlasmioMaterial? = null,
    private val glasmioSettingsProvider: () -> GlassMaterialSettings = { GlassMaterialSettings.DEFAULT },
    private val materialProvider: () -> GlassMaterialSettings = { ModulePrefs.glassMaterial },
    private val onFallback: ((String) -> Unit)? = null,
) : AutoCloseable {
    private val targetReference = WeakReference(target)
    private val sourceReference = WeakReference(source)
    private var backend: Api31Backend? = null
    private var sourceObserver: ViewTreeObserver? = null
    private var targetObserver: ViewTreeObserver? = null
    private var attached = false
    private var geometryDirty = true
    private var sourceNeedsRecord = true
    private var sourceDirtyLatched = false
    private var lastRecordAt = -RECORD_THROTTLE_MS
    private var recordCount = 0L
    private var recording = false
    private var closed = false
    private var fallbackNotified = false
    private var lastGeometry: GpuGlassGeometry.Geometry? = null
    private var lastReadyLogAt = -READY_LOG_INTERVAL_MS
    private var lastFailureLogAt = -FAILURE_LOG_INTERVAL_MS
    private var lastFallbackLogAt = -FAILURE_LOG_INTERVAL_MS
    private var pressProgress = 0f
    private var pressCenterX = Float.NaN
    private var pressCenterY = Float.NaN
    private var pendingRecordReason = "attach"
    private var lastRecordLogAt = -RECORD_LOG_INTERVAL_MS

    private val sourcePreDrawListener = ViewTreeObserver.OnPreDrawListener {
        onPreDraw(sourceFrame = true)
        true
    }
    private val targetPreDrawListener = ViewTreeObserver.OnPreDrawListener {
        onPreDraw(sourceFrame = false)
        true
    }
    private val sourceScrollListener = ViewTreeObserver.OnScrollChangedListener { requestRecord("source-scroll") }
    private val targetLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        geometryDirty = true
        targetReference.get()?.invalidate()
    }
    private val sourceLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        geometryDirty = true
        sourceNeedsRecord = true
        pendingRecordReason = "source-layout"
        targetReference.get()?.invalidate()
    }
    private val targetAttachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            updateVisibility()
            requestRecord("attach")
        }

        override fun onViewDetachedFromWindow(v: View) {
            unregisterObservers()
        }
    }
    private val sourceAttachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            updateVisibility()
            requestRecord("attach")
        }

        override fun onViewDetachedFromWindow(v: View) {
            unregisterObservers()
        }
    }

    init {
        require(GpuGlassGeometry.isSupportedScale(scaleFactor))
        require(radiusPx.isFinite() && radiusPx >= 0f)
        require(density.isFinite() && density > 0f)
    }

    fun attach() {
        if (closed || attached) return
        attached = true
        val target = targetReference.get()
        val source = sourceReference.get()
        if (target == null || source == null) return
        if (isDescendant(target, source) && !excludeTarget) {
            disableForFallback("target-in-source")
            return
        }
        target.addOnAttachStateChangeListener(targetAttachListener)
        source.addOnAttachStateChangeListener(sourceAttachListener)
        target.addOnLayoutChangeListener(targetLayoutListener)
        source.addOnLayoutChangeListener(sourceLayoutListener)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                backend = Api31Backend(density, scaleFactor, glasmioMaterial, glasmioSettingsProvider)
            } catch (error: OutOfMemoryError) {
                logFailure("effect", error)
                notifyFallback("oom")
            } catch (error: Throwable) {
                logFailure("effect", error)
                notifyFallback("effect-error")
            }
        }
        updateVisibility()
    }

    override fun close() {
        if (closed) return
        closed = true
        unregisterObservers()
        val target = targetReference.get()
        val source = sourceReference.get()
        target?.removeOnAttachStateChangeListener(targetAttachListener)
        source?.removeOnAttachStateChangeListener(sourceAttachListener)
        target?.removeOnLayoutChangeListener(targetLayoutListener)
        source?.removeOnLayoutChangeListener(sourceLayoutListener)
        backend?.close()
        backend = null
        lastGeometry = null
        targetReference.clear()
        sourceReference.clear()
    }

    fun requestRecord(reason: String = "explicit") {
        if (closed) return
        if (isTargetInSource()) {
            disableForFallback("target-in-source")
            return
        }
        geometryDirty = true
        sourceNeedsRecord = true
        pendingRecordReason = reason
        if (isVisibleReady()) registerObservers()
        targetReference.get()?.invalidate()
    }

    fun invalidate() = targetReference.get()?.invalidate()

    /** Update effect uniforms from the installed geometry without recording the source subtree. */
    fun refreshMaterial(): Boolean {
        if (closed) return false
        val target = targetReference.get() ?: return false
        val geometry = lastGeometry ?: return false
        if (target.width <= 0 || target.height <= 0) return false
        val requiredBleed = requiredBleed(target.width, target.height, scaleFactor)
        val availableBleed = minOf(
            geometry.targetLeftInSource - geometry.region.left,
            geometry.targetTopInSource - geometry.region.top,
            geometry.region.right - geometry.targetLeftInSource - target.width,
            geometry.region.bottom - geometry.targetTopInSource - target.height,
        )
        if (availableBleed + .5f < requiredBleed) return false
        return try {
            backend?.updateEffect(GpuGlassGeometry.uniforms(
                target.width, target.height, geometry, radiusPx, density, scaleFactor,
                materialProvider(), pressProgress,
            )) ?: return false
            target.invalidate()
            true
        } catch (error: OutOfMemoryError) {
            logFailure("material", error)
            notifyFallback("oom")
            false
        } catch (error: Throwable) {
            logFailure("material", error)
            notifyFallback("effect-error")
            false
        }
    }

    fun setPressProgress(value: Float, centerX: Float? = null, centerY: Float? = null) {
        val next = value.coerceIn(0f, 1f)
        if (closed) return
        val positionChanged = centerX != null && centerY != null &&
            (pressCenterX != centerX || pressCenterY != centerY)
        if (pressProgress == next && !positionChanged) return
        pressProgress = next
        if (centerX != null && centerY != null) { pressCenterX = centerX; pressCenterY = centerY }
        backend?.setPressProgress(next, pressCenterX, pressCenterY)
        if (!refreshMaterial()) requestRecord()
    }

    fun currentPressProgress() = pressProgress

    fun updateVisibility() {
        if (closed) return
        val target = targetReference.get()
        val source = sourceReference.get()
        if (target == null || source == null) {
            unregisterObservers()
            return
        }
        if (isDescendant(target, source) && !excludeTarget) {
            disableForFallback("target-in-source")
            return
        }
        if (!target.isAttachedToWindow || !source.isAttachedToWindow ||
            target.width <= 0 || target.height <= 0 || source.width <= 0 || source.height <= 0 ||
            !target.isShown || !source.isShown || target.windowVisibility != View.VISIBLE ||
            source.windowVisibility != View.VISIBLE) {
            unregisterObservers()
            return
        }
        if (!target.isHardwareAccelerated || !source.isHardwareAccelerated) {
            notifyFallback("software")
            unregisterObservers()
            return
        }
        if (backend == null) {
            notifyFallback("effect-error")
            unregisterObservers()
            return
        }
        registerObservers()
    }

    fun isGpuAvailable(): Boolean {
        if (closed || Build.VERSION.SDK_INT < 31 || backend == null) return false
        val target = targetReference.get() ?: return false
        val source = sourceReference.get() ?: return false
        if (isDescendant(target, source) && !excludeTarget) return false
        return target.isAttachedToWindow && source.isAttachedToWindow && target.width > 0 && target.height > 0 &&
            source.width > 0 && source.height > 0 && target.isShown && source.isShown &&
            target.windowVisibility == View.VISIBLE && source.windowVisibility == View.VISIBLE &&
            target.isHardwareAccelerated && source.isHardwareAccelerated
    }

    private fun isVisibleReady(): Boolean {
        val target = targetReference.get() ?: return false
        val source = sourceReference.get() ?: return false
        if (isDescendant(target, source) && !excludeTarget) return false
        return target.isAttachedToWindow && source.isAttachedToWindow && target.width > 0 && target.height > 0 &&
            source.width > 0 && source.height > 0 && target.isShown && source.isShown &&
            target.windowVisibility == View.VISIBLE && source.windowVisibility == View.VISIBLE
    }

    fun draw(canvas: Canvas): Boolean {
        if (closed || !canvas.isHardwareAccelerated || !isGpuAvailable()) {
            if (!closed && canvas.isHardwareAccelerated) {
                updateVisibility()
            } else if (!closed) {
                notifyFallback("software")
            }
            return false
        }
        val geometry = lastGeometry ?: return false
        val node = backend?.node ?: return false
        val target = targetReference.get() ?: return false
        try {
            val checkpoint = canvas.save()
            canvas.translate(geometry.drawX, geometry.drawY)
            if (scaleFactor != 1f) canvas.scale(1f / scaleFactor, 1f / scaleFactor)
            canvas.drawRenderNode(node)
            canvas.restoreToCount(checkpoint)
            if (geometryChanged(target)) geometryDirty = true
            return true
        } catch (error: OutOfMemoryError) {
            logFailure("draw", error)
            notifyFallback("oom")
            return false
        } catch (error: Throwable) {
            logFailure("draw", error)
            notifyFallback("draw-error")
            return false
        }
    }

    private fun onPreDraw(sourceFrame: Boolean) {
        if (closed || recording) {
            if (recording) geometryDirty = true
            return
        }
        val target = targetReference.get() ?: return
        val source = sourceReference.get() ?: return
        if (!isGpuAvailable()) {
            updateVisibility()
            return
        }
        registerObservers()
        if (sourceFrame) {
            if (source.isDirty) {
                if (!sourceDirtyLatched) {
                    sourceNeedsRecord = true
                    pendingRecordReason = "source-dirty"
                }
                sourceDirtyLatched = true
            } else sourceDirtyLatched = false
        }
        val geometry = try { geometry(source, target) }
        catch (error: OutOfMemoryError) {
            logFailure("geometry", error)
            notifyFallback("oom")
            return
        } catch (error: Throwable) {
            logFailure("geometry", error)
            notifyFallback("geometry-error")
            return
        } ?: return
        val recordedRegion = lastRecordedRegion
        val canReuse = recordedRegion != null && coversTarget(geometry, target, recordedRegion)
        val drawGeometry = if (canReuse) geometry.copy(
            region = requireNotNull(recordedRegion),
            drawX = recordedRegion.left - geometry.targetLeftInSource,
            drawY = recordedRegion.top - geometry.targetTopInSource,
        ) else geometry
        val changed = geometryChanged(drawGeometry, target)
        if (!canReuse && recordedRegion != null) {
            sourceNeedsRecord = true
            pendingRecordReason = "target-outside-capture"
        }
        if (sourceNeedsRecord) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRecordAt >= RECORD_THROTTLE_MS &&
                recordSource(source, target, geometry, pendingRecordReason)) {
                sourceNeedsRecord = false
                geometryDirty = false
                lastRecordAt = now
                val installedRegion = geometry.region
                lastRecordedRegion = installedRegion
                lastGeometry = geometry.copy(
                    drawX = installedRegion.left - geometry.targetLeftInSource,
                    drawY = installedRegion.top - geometry.targetTopInSource,
                )
                lastTargetWidth = target.width
                lastTargetHeight = target.height
                target.invalidate()
                logReady(requireNotNull(lastGeometry), target)
                logRecord(installedRegion, pendingRecordReason, source.isDirty)
            }
        } else if (changed || geometryDirty) {
            val next = if (coversTarget(geometry, target, requireNotNull(recordedRegion))) drawGeometry else return
            try {
                backend?.updateEffect(GpuGlassGeometry.uniforms(
                    target.width, target.height, next, radiusPx, density, scaleFactor,
                    materialProvider(), pressProgress,
                )) ?: return
            } catch (error: OutOfMemoryError) {
                logFailure("effect", error)
                notifyFallback("oom")
                return
            } catch (error: Throwable) {
                logFailure("effect", error)
                notifyFallback("effect-error")
                return
            }
            geometryDirty = false
            lastGeometry = next
            lastTargetWidth = target.width
            lastTargetHeight = target.height
            target.invalidate()
        }
    }

    private fun recordSource(source: View, target: View, geometry: GpuGlassGeometry.Geometry,
        reason: String): Boolean {
        val backend = backend ?: return false
        if (isDescendant(target, source) && !excludeTarget) {
            disableForFallback("target-in-source")
            return false
        }
        val nodeSize = GpuGlassGeometry.nodeSize(geometry.region, scaleFactor) ?: return false
        val uniforms = GpuGlassGeometry.uniforms(
            target.width, target.height, geometry, radiusPx, density, scaleFactor,
            materialProvider(), pressProgress,
        )
        try {
            backend.updateEffect(uniforms)
        } catch (error: OutOfMemoryError) {
            logFailure("effect", error)
            notifyFallback("oom")
            return false
        } catch (error: Throwable) {
            logFailure("effect", error)
            notifyFallback("effect-error")
            return false
        }

        var began = false
        var failure: Throwable? = null
        recording = true
        try {
            backend.node.setPosition(0, 0, nodeSize.width, nodeSize.height)
            val recordingCanvas = backend.node.beginRecording(nodeSize.width, nodeSize.height)
            began = true
            recordingCanvas.scale(scaleFactor, scaleFactor)
            recordingCanvas.translate(-geometry.region.left, -geometry.region.top)
            withTargetExcluded(source, target) {
                val region = geometry.region
                val layer = recordingCanvas.saveLayer(region.left, region.top, region.right, region.bottom,
                    backend.colorMatrixPaint)
                try {
                    if (glasmioMaterial != null) {
                        GlasmioGlassDrawable.withRegisteredGlassBackgroundsExcluded(source) {
                            FrostedAnalysisView.withGpuCaptureExcluded(source) { source.draw(recordingCanvas) }
                        }
                    } else FrostedAnalysisView.withGpuCaptureExcluded(source) { source.draw(recordingCanvas) }
                } finally { recordingCanvas.restoreToCount(layer) }
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            if (began) {
                try {
                    backend.node.endRecording()
                } catch (error: Throwable) {
                    if (failure == null) failure = error
                }
            }
            recording = false
        }
        if (failure != null) {
            if (failure is OutOfMemoryError) {
                logFailure("record", failure!!)
                notifyFallback("oom")
            } else {
                logFailure("record", failure!!)
                notifyFallback("record-error")
            }
            return false
        }
        return true
    }

    private fun withTargetExcluded(source: View, target: View, block: () -> Unit) {
        if (!excludeTarget || source === target || !isDescendantOf(target, source)) {
            block()
            return
        }
        val originalAlpha = target.alpha
        try {
            target.alpha = 0f
            block()
        } finally {
            target.alpha = originalAlpha
        }
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    private fun geometry(source: View, target: View): GpuGlassGeometry.Geometry? {
        val sourceOrigin = IntArray(2)
        val targetOrigin = IntArray(2)
        try {
            source.getLocationOnScreen(sourceOrigin)
            target.getLocationOnScreen(targetOrigin)
        } catch (_: Throwable) {
            source.getLocationInWindow(sourceOrigin)
            target.getLocationInWindow(targetOrigin)
        }
        return GpuGlassGeometry.compute(
            source.width,
            source.height,
            target.width,
            target.height,
            (targetOrigin[0] - sourceOrigin[0]).toFloat(),
            (targetOrigin[1] - sourceOrigin[1]).toFloat(),
            requiredBleed(target.width, target.height, scaleFactor) +
                (if (glasmioMaterial == null) CAPTURE_POSITION_SLACK_DP else GLASMIO_POSITION_SLACK_DP) * density,
        )
    }

    private fun coversTarget(geometry: GpuGlassGeometry.Geometry, target: View,
        region: GpuGlassGeometry.Rect): Boolean {
        val bleed = requiredBleed(target.width, target.height, scaleFactor)
        return geometry.targetLeftInSource - bleed >= region.left &&
            geometry.targetTopInSource - bleed >= region.top &&
            geometry.targetLeftInSource + target.width + bleed <= region.right &&
            geometry.targetTopInSource + target.height + bleed <= region.bottom
    }

    private fun requiredBleed(width: Int, height: Int, scale: Float): Float {
        val material = glasmioMaterial ?: return GpuGlassGeometry.requiredCaptureBleedPx(
            density, materialProvider(), minimumBleedPx = MIN_CAPTURE_BLEED_DP * density)
        val scaledDensity = density * scale
        val optics = GlasmioMaterialGeometry.optics(minOf(width, height) * scale / scaledDensity,
            material, glasmioSettingsProvider())
        return maxOf(MIN_CAPTURE_BLEED_DP * density,
            GlasmioMaterialGeometry.captureBleedPx(optics.copy(blurDp = maxOf(optics.blurDp, 8f)), density))
    }

    private fun geometryChanged(target: View): Boolean {
        val source = sourceReference.get() ?: return true
        val geometry = try { geometry(source, target) } catch (_: Throwable) { return true }
        return geometryChanged(geometry, target)
    }

    private fun geometryChanged(geometry: GpuGlassGeometry.Geometry?, target: View): Boolean =
        geometry != lastGeometry || target.width != lastTargetWidth || target.height != lastTargetHeight

    private var lastTargetWidth = -1
    private var lastTargetHeight = -1
    private var lastRecordedRegion: GpuGlassGeometry.Rect? = null

    private fun isTargetInSource(): Boolean {
        val target = targetReference.get() ?: return false
        val source = sourceReference.get() ?: return false
        return !excludeTarget && isDescendant(target, source)
    }

    private fun disableForFallback(reason: String) {
        if (closed) return
        unregisterObservers()
        backend?.close()
        backend = null
        notifyFallback(reason)
    }

    private fun registerObservers() {
        val source = sourceReference.get() ?: return
        val target = targetReference.get() ?: return
        val sourceTree = source.viewTreeObserver.takeIf { it.isAlive }
        val targetTree = target.viewTreeObserver.takeIf { it.isAlive }
        if (sourceTree != null && sourceObserver !== sourceTree) {
            sourceObserver?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(sourcePreDrawListener)
                it.removeOnPreDrawListener(targetPreDrawListener)
                it.removeOnScrollChangedListener(sourceScrollListener)
            }
            sourceTree.addOnPreDrawListener(sourcePreDrawListener)
            sourceTree.addOnScrollChangedListener(sourceScrollListener)
            sourceObserver = sourceTree
        }
        if (targetTree == null || targetTree === sourceTree) {
            targetObserver?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(targetPreDrawListener)
            }
            targetObserver = null
        }
        if (targetTree != null && targetTree !== sourceTree && targetObserver !== targetTree) {
            targetObserver?.takeIf { it.isAlive }?.let {
                it.removeOnPreDrawListener(targetPreDrawListener)
            }
            targetTree.addOnPreDrawListener(targetPreDrawListener)
            targetObserver = targetTree
        }
    }

    private fun unregisterObservers() {
        sourceObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(sourcePreDrawListener)
            it.removeOnScrollChangedListener(sourceScrollListener)
        }
        targetObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(targetPreDrawListener)
        }
        val source = sourceReference.get()
        val target = targetReference.get()
        source?.viewTreeObserver?.takeIf { it.isAlive }?.let {
            it.removeOnPreDrawListener(sourcePreDrawListener)
            it.removeOnScrollChangedListener(sourceScrollListener)
        }
        target?.viewTreeObserver?.takeIf { it.isAlive && it !== source?.viewTreeObserver }?.let {
            it.removeOnPreDrawListener(targetPreDrawListener)
        }
        sourceObserver = null
        targetObserver = null
    }

    private fun logReady(geometry: GpuGlassGeometry.Geometry, target: View) {
        val now = SystemClock.uptimeMillis()
        if (now - lastReadyLogAt < READY_LOG_INTERVAL_MS) return
        lastReadyLogAt = now
        MoodLog.i(
            "GLASS_GPU_READY api=${Build.VERSION.SDK_INT} lens=${Build.VERSION.SDK_INT >= 33} " +
                "w=${target.width} h=${target.height} " +
                "region=${geometry.region.left},${geometry.region.top},${geometry.region.right},${geometry.region.bottom} " +
                "draw=${geometry.drawX},${geometry.drawY} scale=$scaleFactor",
        )
    }

    private fun logRecord(region: GpuGlassGeometry.Rect, reason: String, sourceDirtyAfter: Boolean) {
        recordCount++
        val now = SystemClock.uptimeMillis()
        if (now - lastRecordLogAt < RECORD_LOG_INTERVAL_MS) return
        lastRecordLogAt = now
        MoodLog.i("GLASS_GPU_RECORD count=$recordCount reason=$reason region=${region.width}x${region.height} " +
            "sourceDirtyAfterDraw=$sourceDirtyAfter")
    }

    private fun logFailure(stage: String, error: Throwable) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFailureLogAt < FAILURE_LOG_INTERVAL_MS) return
        lastFailureLogAt = now
        MoodLog.w("GLASS_GPU_RECORD_FAILED stage=$stage reason=${error.javaClass.simpleName}: ${error.message}\n" +
            error.stackTraceToString())
    }

    private fun notifyFallback(reason: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFallbackLogAt >= FAILURE_LOG_INTERVAL_MS) {
            lastFallbackLogAt = now
            MoodLog.w("GLASS_GPU_FALLBACK reason=$reason")
        }
        if (fallbackNotified || closed) return
        fallbackNotified = true
        runCatching { onFallback?.invoke(reason) }
    }

    @RequiresApi(31)
    private class Api31Backend(private val density: Float, private val scaleFactor: Float,
        private val glasmioMaterial: GlasmioMaterial?,
        private val glasmioSettingsProvider: () -> GlassMaterialSettings) {
        val node = RenderNode("YanwaiGpuGlass")
        val colorMatrixPaint = Paint().apply {
            if (glasmioMaterial == null) colorFilter = ColorMatrixColorFilter(ColorMatrix(AuraColorMatrix.values))
        }
        private val effectInstallPolicy = GpuRenderEffectInstallPolicy()
        private var blur: RenderEffect? = null
        private var lens: Api33Lens? = null
        private var blurRadius = Float.NaN
        private var lastEffectLogAt = -FAILURE_LOG_INTERVAL_MS
        private var pressProgress = 0f
        private var pressCenterX = Float.NaN
        private var pressCenterY = Float.NaN

        fun setPressProgress(value: Float, centerX: Float, centerY: Float) {
            pressProgress = value.coerceIn(0f, 1f)
            pressCenterX = centerX
            pressCenterY = centerY
        }

        private fun diagnoseEffect(branch: String, effect: RenderEffect): Boolean {
            val changed = node.setRenderEffect(effect)
            val now = SystemClock.uptimeMillis()
            if (now - lastEffectLogAt >= EFFECT_LOG_INTERVAL_MS) {
                lastEffectLogAt = now
                MoodLog.i("GLASS_GPU_EFFECT branch=$branch setRenderEffect=$changed " +
                    "effect=${System.identityHashCode(effect)}")
            }
            return changed
        }

        fun updateEffect(uniforms: GpuGlassGeometry.Uniforms) {
            val optics = glasmioMaterial?.let { material ->
                GlasmioMaterialGeometry.optics(
                    minOf(uniforms.sizeWidth, uniforms.sizeHeight) / uniforms.density, material,
                    glasmioSettingsProvider())
            }
            val blurValue = optics?.let {
                if (pressProgress > 0f) GlasmioMaterialGeometry.pressBlurDp(pressProgress) else it.blurDp
            }
                ?.times(uniforms.density) ?: uniforms.blurRadius
            val lensEnabled = Build.VERSION.SDK_INT >= 33 && if (optics != null)
                optics.heightDp > 0f && optics.amountDp != 0f
            else uniforms.refractionHeight > 0f && uniforms.refractionAmount != 0f
            val pressEnabled = glasmioMaterial != null && Build.VERSION.SDK_INT >= 33 && pressProgress > 0f &&
                glasmioSettingsProvider().normalized.press > 0
            val opticalLens = if (glasmioMaterial != null && Build.VERSION.SDK_INT >= 33) {
                (lens ?: Api33Lens(glasmioMaterial, glasmioSettingsProvider).also { lens = it })
                    .also { it.update(uniforms, pressProgress, pressCenterX, pressCenterY) }
            } else if (lensEnabled) (lens ?: Api33Lens(null, glasmioSettingsProvider).also { lens = it })
                .also { it.update(uniforms, 0f, Float.NaN, Float.NaN) } else null
            val key = GpuRenderEffectInstallPolicy.Key(blurValue, lensEnabled, pressEnabled)
            if (!effectInstallPolicy.shouldInstall(key)) return // Uniform changes never replace the installed effect.
            val blurEffect = if (blur == null || blurRadius != blurValue) {
                blurEffect(blurValue).also { blur = it; blurRadius = blurValue }
            } else requireNotNull(blur)
            val lens = opticalLens
            val baseEffect = when {
                lensEnabled && glasmioMaterial == null ->
                    RenderEffect.createChainEffect(requireNotNull(lens).effect, blurEffect)
                lensEnabled -> GlasmioEffectChain.chain(blurEffect, requireNotNull(lens).effect)
                else -> blurEffect
            }
            val nextEffect = if (pressEnabled)
                RenderEffect.createChainEffect(requireNotNull(requireNotNull(opticalLens).pressEffect), baseEffect)
            else baseEffect
            val branch = when {
                lensEnabled -> "lens-blur"
                Build.VERSION.SDK_INT >= 33 -> "blur-only"
                else -> "api31-blur-only"
            }
            // A false return reports that the RenderNode value did not change. It is not
            // an exception; the same effect object stays installed and no CPU fallback starts.
            diagnoseEffect(branch, nextEffect)
            effectInstallPolicy.markInstalled(key)
        }

        fun close() {
            runCatching { node.setRenderEffect(null) }
            runCatching { node.discardDisplayList() }
            lens = null
            blur = null
            effectInstallPolicy.clear()
            blurRadius = Float.NaN
        }

        @RequiresApi(33)
        private class Api33Lens(private val glasmioMaterial: GlasmioMaterial?,
            private val glasmioSettingsProvider: () -> GlassMaterialSettings) {
            private val pressShader = glasmioMaterial?.let { android.graphics.RuntimeShader(GlasmioPressGlowShader) }
            val pressEffect = pressShader?.let { RenderEffect.createRuntimeShaderEffect(it, "content") }
            private val shader = android.graphics.RuntimeShader(
                if (glasmioMaterial == null) GlassLensShader.SOURCE else GlasmioGlassRefractionShader)
            val effect = RenderEffect.createRuntimeShaderEffect(shader, "content")
            private var last = FloatArray(0)
            private var lastUniformLogAt = -500L

            fun update(uniforms: GpuGlassGeometry.Uniforms, pressProgress: Float,
                pressCenterX: Float, pressCenterY: Float) {
                val press = pressProgress.coerceIn(0f, 1f)
                if (glasmioMaterial != null) {
                    val optics = GlasmioMaterialGeometry.optics(
                        minOf(uniforms.sizeWidth, uniforms.sizeHeight) / uniforms.density, glasmioMaterial,
                        glasmioSettingsProvider())
                    val multiplier = 1f + press * .3f * glasmioSettingsProvider().normalized.press / 100f
                    val radius = uniforms.cornerRadius
                    shader.setFloatUniform("size", uniforms.sizeWidth, uniforms.sizeHeight)
                    shader.setFloatUniform("cornerRadii", radius, radius, radius, radius)
                    // The bounded window capture may clip at one screen edge, so padding is per-axis.
                    shader.setFloatUniform("capturePadding", -uniforms.offsetX, -uniforms.offsetY)
                    shader.setFloatUniform("height", optics.heightDp * uniforms.density * multiplier)
                    shader.setFloatUniform("amount", optics.amountDp * uniforms.density * multiplier)
                    shader.setFloatUniform("outerHeight", optics.outerHeightDp * uniforms.density * multiplier)
                    shader.setFloatUniform("outerAmount", optics.outerAmountDp * uniforms.density * multiplier)
                    shader.setFloatUniform("refractionOpacity", optics.refractionOpacity)
                    shader.setFloatUniform("refractionEdgeWidth", uniforms.density)
                    shader.setFloatUniform("depthEffect", if (press > .01f) 1f else 0f)
                    shader.setFloatUniform("chromatic", if (glasmioSettingsProvider().normalized.dispersion) 1f else 0f)
                    configurePress(uniforms.sizeWidth, uniforms.sizeHeight, uniforms.density, press,
                        pressCenterX, pressCenterY, uniforms.offsetX, uniforms.offsetY)
                    return
                }
                val values = floatArrayOf(
                    uniforms.sizeWidth, uniforms.sizeHeight, uniforms.offsetX, uniforms.offsetY,
                    uniforms.cornerRadius, uniforms.refractionHeight, uniforms.refractionAmount,
                    uniforms.depthEffect, uniforms.chromaticAberration, uniforms.density,
                )
                if (!values.contentEquals(last)) {
                    shader.setFloatUniform("size", uniforms.sizeWidth, uniforms.sizeHeight)
                    shader.setFloatUniform("offset", uniforms.offsetX, uniforms.offsetY)
                    shader.setFloatUniform(
                        "cornerRadii", uniforms.cornerRadius, uniforms.cornerRadius,
                        uniforms.cornerRadius, uniforms.cornerRadius,
                    )
                    shader.setFloatUniform("refractionHeight", uniforms.refractionHeight)
                    shader.setFloatUniform("refractionAmount", uniforms.refractionAmount)
                    shader.setFloatUniform("depthEffect", uniforms.depthEffect)
                    shader.setFloatUniform("chromaticAberration", uniforms.chromaticAberration)
                    last = values
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUniformLogAt >= UNIFORM_LOG_INTERVAL_MS) {
                        lastUniformLogAt = now
                        MoodLog.d("GLASS_LENS_UNIFORMS h=${uniforms.refractionHeight} " +
                            "a=${uniforms.refractionAmount} chroma=${uniforms.chromaticAberration} " +
                        "density=${uniforms.density}")
                    }
                }
            }

            private fun configurePress(width: Float, height: Float, density: Float, progress: Float,
                centerX: Float, centerY: Float, offsetX: Float, offsetY: Float) {
                val press = pressShader ?: return
                val dimension = minOf(width, height)
                val compact = maxOf(width, height) / density < 120f
                val setting = glasmioSettingsProvider().normalized.press / 100f
                val paddingX = (-offsetX).coerceAtLeast(0f)
                val paddingY = (-offsetY).coerceAtLeast(0f)
                press.setFloatUniform("pressCenter",
                    paddingX + if (centerX.isFinite()) centerX else width * .5f,
                    paddingY + if (centerY.isFinite()) centerY else height * .5f)
                press.setFloatUniform("pressRadius", minOf(dimension * .75f, 80f * density),
                    minOf(dimension * .75f, 80f * density))
                press.setFloatUniform("pressOpacity", progress * setting, progress * setting * if (compact) 1f else .3f)
                press.setFloatUniform("pressDodgeGain", 2.5f)
                press.setFloatUniform("pressBounds", paddingX, paddingY, paddingX + width, paddingY + height)
                press.setFloatUniform("pressRoundBounds", 0f)
                val radius = minOf(dimension * .5f, 24f * density)
                press.setFloatUniform("pressWashRadii", radius, radius)
            }
        }

        private fun blurEffect(radius: Float): RenderEffect =
            GlasmioBlurEffect.create(radius) ?: if (radius <= 0f) RenderEffect.createOffsetEffect(0f, 0f)
            else RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
    }

    private companion object {
        const val MIN_CAPTURE_BLEED_DP = 24f
        const val CAPTURE_POSITION_SLACK_DP = 160f
        const val GLASMIO_POSITION_SLACK_DP = 32f
        const val RECORD_THROTTLE_MS = 150L
        const val RECORD_LOG_INTERVAL_MS = 5_000L
        const val UNIFORM_LOG_INTERVAL_MS = 500L
        const val EFFECT_LOG_INTERVAL_MS = 5_000L
        const val READY_LOG_INTERVAL_MS = 10_000L
        const val FAILURE_LOG_INTERVAL_MS = 10_000L
    }
}
